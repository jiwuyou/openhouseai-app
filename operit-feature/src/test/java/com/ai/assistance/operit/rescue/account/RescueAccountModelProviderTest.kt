package com.ai.assistance.operit.rescue.account

import com.ai.assistance.operit.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class RescueAccountModelProviderTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val revisions = MutableStateFlow(0L)
    private var granted = true
    private var directory = listOf(model("first"), model("second"))
    private var read: suspend () -> List<RescueAccountCatalogModel> = { directory }
    private fun store() = RescueAccountModelStore(context)
    private fun provider() = RescueAccountModelProvider(store(), { granted }, { read() }, revisions, Int::toString)
    private fun model(id: String) = RescueAccountCatalogModel(id, "Display $id")

    @Test fun selectsExactModelAndRestoresSelectionWhenProviderIsRecreated() = runBlocking {
        val original = provider()
        assertEquals(RescueAccountCatalog.Ready(directory), original.refresh())
        original.selectAccountModel("second")
        assertEquals(RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID, store().selection().providerId)
        directory = directory.reversed()
        assertEquals("second", provider().prepareTurn().modelId)
    }

    @Test fun legacyAccountModeChoosesOnceFromTheActualDirectory() = runBlocking {
        context.getSharedPreferences("rescue_model_route", 0).edit().putBoolean("deepseek_account", true).commit()
        assertTrue(store().selection().legacy)
        val selected = provider().prepareTurn().modelId
        assertTrue(directory.any { it.id == selected })
        assertFalse(store().selection().legacy)
        directory = directory.reversed()
        assertEquals(selected, provider().prepareTurn().modelId)
    }

    @Test fun discoveringModelsDoesNotOverrideConfiguredProviderAndCanSwitchBack() = runBlocking {
        val provider = provider()
        provider.selectConfigured()
        assertTrue(provider.refresh() is RescueAccountCatalog.Ready)
        assertFalse(provider.selection().active)
        provider.selectAccountModel("second")
        provider.selectConfigured()
        assertFalse(provider.selection().active)
        assertEquals("second", provider.selection().modelId)
    }

    @Test fun unavailableOrSignedOutNeverChoosesAnotherModelOrProvider() = runBlocking {
        val provider = provider()
        provider.refresh()
        provider.selectAccountModel("second")
        directory = listOf(model("first"))
        assertEquals(R.string.rescue_account_model_unavailable.toString(), failureMessage { provider.prepareTurn() })
        granted = false
        assertEquals(R.string.rescue_deepseek_chat_sign_in_required.toString(), failureMessage { provider.prepareTurn() })
        assertEquals("second", provider.selection().modelId)
        assertTrue(provider.selection().active)
    }

    @Test fun directoryDistinguishesEmptyFailureAndSignedOut() = runBlocking {
        val provider = provider()
        directory = emptyList()
        assertEquals(RescueAccountCatalog.Empty, provider.refresh())
        read = { error("offline fixture") }
        assertEquals(RescueAccountCatalog.Failed(R.string.rescue_account_catalog_failed.toString()), provider.refresh())
        granted = false
        assertEquals(RescueAccountCatalog.SignedOut, provider.refresh())
    }

    @Test fun inFlightDirectoryDoesNotCarryAcrossAccountChanges() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<List<RescueAccountCatalogModel>>()
        read = { entered.complete(Unit); response.await() }
        val provider = provider()
        val request = async { provider.refresh() }
        entered.await()
        assertEquals(RescueAccountCatalog.Loading, provider.currentCatalog())
        revisions.value++
        response.complete(listOf(model("old-only")))
        assertEquals(RescueAccountCatalog.Idle, request.await())
        assertEquals(RescueAccountCatalog.Idle, provider.currentCatalog())
        read = { listOf(model("new-only")) }
        assertEquals(RescueAccountCatalog.Ready(listOf(model("new-only"))), provider.refresh())
    }

    private suspend fun failureMessage(block: suspend () -> Unit): String? {
        try {
            block()
            fail("Expected the request to be rejected")
        } catch (failure: RescueDeepSeekAccountException) {
            return failure.message
        }
        return null
    }
}
