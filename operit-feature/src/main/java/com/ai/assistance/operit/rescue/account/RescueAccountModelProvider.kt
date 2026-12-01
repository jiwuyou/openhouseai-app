package com.ai.assistance.operit.rescue.account

import android.content.Context
import android.content.SharedPreferences
import com.ai.assistance.operit.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID = "deepseek-account"

internal data class RescueAccountSelection(val providerId: String?, val modelId: String?, val legacy: Boolean) {
    val active: Boolean get() = providerId == RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID
}

/** The account selection shares the existing private route namespace; the API Key registry is independent. */
internal class RescueAccountModelStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("rescue_model_route", Context.MODE_PRIVATE)

    fun selection(): RescueAccountSelection = synchronized(lock) {
        val providerId = prefs.getString(KEY_PROVIDER, null)
        val legacy = providerId == null && prefs.getBoolean(KEY_LEGACY, false)
        RescueAccountSelection(
            providerId = if (legacy) RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID else providerId,
            modelId = prefs.getString(KEY_MODEL, null),
            legacy = legacy,
        )
    }

    fun observeSelection() = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_PROVIDER || key == KEY_MODEL || key == KEY_LEGACY) trySend(selection())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(selection())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    fun selectAccountModel(modelId: String) = synchronized(lock) {
        require(modelId.isNotBlank())
        prefs.edit().putString(KEY_PROVIDER, RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID)
            .putString(KEY_MODEL, modelId).remove(KEY_LEGACY).apply()
    }

    fun selectConfigured() = synchronized(lock) {
        prefs.edit().putString(KEY_PROVIDER, "configured").remove(KEY_LEGACY).apply()
    }

    fun grantChanged(forgetModel: Boolean) = synchronized(lock) {
        RescueAccountGrantChanges.advance()
        if (forgetModel) prefs.edit().remove(KEY_MODEL).apply()
    }

    fun <T> whileCatalogCurrent(revision: Long, revisions: StateFlow<Long>, action: () -> T): T? = synchronized(lock) {
        if (revisions.value == revision) action() else null
    }

    /** Only the old account toggle may choose the former default automatically, and only once. */
    fun migrateLegacy(models: List<String>) = synchronized(lock) {
        if (selection().legacy) selectRescueAccountModel(models)?.let(::selectAccountModel)
    }

    private companion object {
        val lock = Any()
        const val KEY_PROVIDER = "active_provider_id"
        const val KEY_MODEL = "account_model_id"
        const val KEY_LEGACY = "deepseek_account"
    }
}

internal object RescueAccountGrantChanges {
    private val generation = MutableStateFlow(0L)
    val revisions: StateFlow<Long> get() = generation
    fun advance() { generation.update { it + 1 } }
}

internal data class RescueAccountCatalogModel(val id: String, val name: String)

internal sealed interface RescueAccountCatalog {
    data object Idle : RescueAccountCatalog
    data object Loading : RescueAccountCatalog
    data object SignedOut : RescueAccountCatalog
    data object Empty : RescueAccountCatalog
    data class Failed(val message: String) : RescueAccountCatalog
    data class Ready(val models: List<RescueAccountCatalogModel>) : RescueAccountCatalog
}

/** An exact account model selected for one turn. No token or credential identifier is part of it. */
data class RescueAccountTurnModel internal constructor(val modelId: String, internal val revision: Long)

/** Rescue-local provider backed by the existing Rust account transport. */
internal class RescueAccountModelProvider internal constructor(
    private val store: RescueAccountModelStore,
    private val hasGrant: suspend () -> Boolean,
    private val loadCatalog: suspend () -> List<RescueAccountCatalogModel>,
    private val revisions: StateFlow<Long>,
    private val prompt: (Int) -> String,
) {
    private data class Snapshot(val revision: Long, val catalog: RescueAccountCatalog)
    private val snapshots = MutableStateFlow(Snapshot(revisions.value, RescueAccountCatalog.Idle))
    private val refreshLock = Mutex()
    private val accountChanged get() = prompt(R.string.rescue_account_provider_changed)
    private val signInRequired get() = prompt(R.string.rescue_deepseek_chat_sign_in_required)

    val catalog = combine(snapshots, revisions) { snapshot, revision -> snapshot.current(revision) }
        .distinctUntilChanged()
    fun currentCatalog(): RescueAccountCatalog = snapshots.value.current(revisions.value)
    fun selection(): RescueAccountSelection = store.selection()
    fun observeSelection() = store.observeSelection()
    fun selectConfigured() = store.selectConfigured()

    private fun Snapshot.current(revision: Long): RescueAccountCatalog =
        if (this.revision == revision) catalog else RescueAccountCatalog.Idle

    suspend fun refresh(): RescueAccountCatalog = refreshLock.withLock {
        val revision = revisions.value
        snapshots.value = Snapshot(revision, RescueAccountCatalog.Loading)
        val result = try {
            if (!hasGrant()) RescueAccountCatalog.SignedOut
            else loadCatalog().distinctBy { it.id }.let { models ->
                if (models.isEmpty()) RescueAccountCatalog.Empty else RescueAccountCatalog.Ready(models)
            }
        } catch (cancelled: CancellationException) {
            snapshots.value = Snapshot(revision, RescueAccountCatalog.Idle)
            throw cancelled
        } catch (failure: Exception) {
            if (runCatching { hasGrant() }.getOrDefault(true).not()) RescueAccountCatalog.SignedOut
            else RescueAccountCatalog.Failed(
                (failure as? RescueDeepSeekAccountException)?.message ?: prompt(R.string.rescue_account_catalog_failed),
            )
        }
        // A response for a prior grant cannot populate the new account's picker or migrate its model.
        if (revision != revisions.value) return@withLock RescueAccountCatalog.Idle
        store.whileCatalogCurrent(revision, revisions) {
            if (result is RescueAccountCatalog.Ready) store.migrateLegacy(result.models.map { it.id })
            snapshots.value = Snapshot(revision, result)
            result
        } ?: RescueAccountCatalog.Idle
    }

    fun selectAccountModel(modelId: String) {
        val snapshot = snapshots.value
        store.whileCatalogCurrent(snapshot.revision, revisions) {
            val ready = snapshot.catalog as? RescueAccountCatalog.Ready
            if (ready?.models?.any { it.id == modelId } != true) {
                throw RescueDeepSeekAccountException(prompt(R.string.rescue_account_model_unavailable))
            }
            store.selectAccountModel(modelId)
        } ?: throw RescueDeepSeekAccountException(accountChanged)
    }

    suspend fun prepareTurn(): RescueAccountTurnModel {
        val before = store.selection()
        if (!before.active) throw RescueDeepSeekAccountException(accountChanged)
        val revision = revisions.value
        val fresh = refresh()
        if (fresh is RescueAccountCatalog.SignedOut) throw RescueDeepSeekAccountException(signInRequired)
        if (revision != revisions.value || fresh === RescueAccountCatalog.Idle) {
            if (!hasGrant()) throw RescueDeepSeekAccountException(signInRequired)
            throw RescueDeepSeekAccountException(accountChanged)
        }
        val after = store.selection()
        if (!after.active || (!before.legacy && before != after)) throw RescueDeepSeekAccountException(accountChanged)
        if (fresh is RescueAccountCatalog.Failed) throw RescueDeepSeekAccountException(fresh.message)
        if (fresh is RescueAccountCatalog.Empty) throw RescueDeepSeekAccountException(prompt(R.string.rescue_account_catalog_empty))
        val selected = after.modelId ?: throw RescueDeepSeekAccountException(prompt(R.string.rescue_account_model_choose))
        when (fresh) {
            is RescueAccountCatalog.Ready -> if (fresh.models.any { it.id == selected }) return RescueAccountTurnModel(selected, revision)
            else -> Unit
        }
        throw RescueDeepSeekAccountException(prompt(R.string.rescue_account_model_unavailable))
    }

    companion object {
        @Volatile private var instance: RescueAccountModelProvider? = null
        fun get(context: Context): RescueAccountModelProvider = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                val auth = RescueDeepSeekAccountAuth(app)
                val inference = RescueDeepSeekAccountInference(app)
                RescueAccountModelProvider(RescueAccountModelStore(app), auth::hasStoredGrant,
                    inference::models, RescueAccountGrantChanges.revisions, app::getString).also { instance = it }
            }
        }
    }
}
