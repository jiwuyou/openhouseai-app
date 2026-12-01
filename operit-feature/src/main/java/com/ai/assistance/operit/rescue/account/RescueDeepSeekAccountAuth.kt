package com.ai.assistance.operit.rescue.account

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.ai.assistance.operit.R
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Credentials for the internal DeepSeek account protocol, encrypted by Android Keystore. */
internal class RescueDeepSeekAccountCredentialStore(context: Context) {
    private val modelSelection = RescueAccountModelStore(context)
    private val fence = AccountInstallationFence(java.io.File(context.noBackupFilesDir, "rescue-account-epoch"))
    private data class LoginAttempt(val identity: Any, val epoch: String)
    private val preferences = EncryptedSharedPreferences.create(
        context.applicationContext,
        PREFERENCES_NAME,
        MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    private val grants = AccountGrantPersistence(
        read = { preferences.getString(KEY_TOKEN, null) },
        write = { token ->
            val editor = preferences.edit()
            if (token == null) editor.remove(KEY_TOKEN) else editor.putString(KEY_TOKEN, token)
            editor.commit()
        },
    )

    fun hasGrant(): Boolean = token() != null

    fun token(): String? = fence.locked { state, _ ->
        if (state.restoring || preferences.getString("grant_epoch", null) != state.epoch) null
        else grants.token()
    }

    fun deviceId(): String = preferences.getString(KEY_DEVICE_ID, null)?.takeIf(String::isNotBlank)
        ?: UUID.randomUUID().toString().also { id ->
            check(preferences.edit().putString(KEY_DEVICE_ID, id).commit()) {
                "Could not persist DeepSeek device identity"
            }
        }

    fun beginLogin(): Any = commitGuard.begin().let { identity ->
        fence.locked { state, _ ->
            check(!state.restoring) { "Snapshot restore requires a new login" }
            LoginAttempt(identity, state.epoch)
        }
    }

    fun saveGrant(attempt: Any, token: String, operation: kotlin.coroutines.CoroutineContext): Boolean {
        val login = attempt as LoginAttempt
        return commitGuard.commit(login.identity, operation) {
            fence.locked { state, _ ->
                check(!state.restoring && state.epoch == login.epoch) { "Login revoked by snapshot restore" }
                operation.ensureActive()
                synchronized(credentialLock) {
                    require(token.isNotBlank())
                    check(preferences.edit().putString("grant_epoch", state.epoch)
                        .putString(KEY_TOKEN, token).commit()) { "Could not persist account credentials" }
                    modelSelection.grantChanged(forgetModel = true)
                }
            }
        }
    }

    fun clearRejectedGrant(rejected: String) = commitGuard.revokeIf(
        matches = { token() == rejected },
        clear = { removeStoredGrant() },
    )

    fun cancelLogin(attempt: Any) = commitGuard.cancel((attempt as LoginAttempt).identity) { removeStoredGrant() }

    fun clearGrant() = commitGuard.revoke { removeStoredGrant() }

    fun beginSnapshotRestore() {
        // Advance the installation epoch first; cached grants in other processes become unusable.
        fence.beginRestore()
        commitGuard.beginRestore { removeStoredGrant() }
    }

    fun endSnapshotRestore() {
        commitGuard.endRestore()
        fence.endRestore()
    }

    private fun removeStoredGrant() = synchronized(credentialLock) {
        grants.clear()
        modelSelection.grantChanged(forgetModel = false)
    }

    private companion object {
        val credentialLock = Any()
        val commitGuard = AccountCommitGuard()
        const val PREFERENCES_NAME = "rescue_deepseek_account_secure_rust"
        const val KEY_TOKEN = "account_grant"
        const val KEY_DEVICE_ID = "device_id"
    }
}

/** Rescue-owned PKCE/browser flow. Only the private Auth store persists the grant; JNI uses it in-process. */
class RescueDeepSeekAccountAuth(context: Context) {
    private val appContext = context.applicationContext
    private val credentials by lazy { RescueDeepSeekAccountCredentialStore(appContext) }
    private val modelSelection = RescueAccountModelStore(appContext)

    fun usesAccount(): Boolean = modelSelection.selection().active
    internal fun observeAccountSelection() = modelSelection.observeSelection().map { it.active }.distinctUntilChanged()

    internal suspend fun requireStoredGrantForChat() {
        val available = try {
            hasStoredGrant()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw RescueDeepSeekAccountException(appContext.getString(R.string.rescue_deepseek_storage_error))
        }
        if (!available) throw RescueDeepSeekAccountException(appContext.getString(R.string.rescue_deepseek_chat_sign_in_required))
    }

    suspend fun hasStoredGrant(): Boolean = withContext(Dispatchers.IO) { credentials.hasGrant() }
    internal suspend fun grantForPiTurn(model: RescueAccountTurnModel): String = withContext(Dispatchers.IO) {
        val grant = credentials.token()
            ?: throw RescueDeepSeekAccountException(appContext.getString(R.string.rescue_deepseek_chat_sign_in_required))
        if (model.revision != RescueAccountGrantChanges.revisions.value) {
            throw RescueDeepSeekAccountException(appContext.getString(R.string.rescue_account_provider_changed))
        }
        grant
    }

    internal suspend fun clearRejectedPiGrant(grant: String) = withContext(Dispatchers.IO) {
        credentials.clearRejectedGrant(grant)
    }

    private val transport = RescueRustAccountTransport(appContext)

    suspend fun signIn(activity: Activity) {
        val generation = loginStep("prepare_storage") {
            withContext(Dispatchers.IO) { credentials.beginLogin() }
        }
        val verifier = randomUrlSafe(32)
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
        )
        val state = randomUrlSafe(32)
        val callbackServer = loginStep("prepare_callback") { LoopbackOAuthCallbackServer(state) }
        var authorizeId: String? = null
        try {
            val authorizeUrl = loginStep("auth_init") {
                val init = platformRequest(
                    "auth_init",
                    JSONObject()
                        .put("code_challenge", challenge)
                        .put("state", state)
                        .put("redirect_uri", callbackServer.redirectUri),
                )
                authorizeId = init.getString("authorize_id")
                val expiresIn = init.getLong("expires_in_ms").coerceIn(1, MAX_ATTEMPT_SECONDS * 1000)
                val validatedUrl = requirePlatformUrl(init.getString("authorize_url"), AUTHORIZE_PATH)
                callbackServer.setDeadline(SystemClock.elapsedRealtime() + expiresIn)
                validatedUrl
            }
            withContext(Dispatchers.Main) {
                val provider = loginStep("browser_match") { findAuthorizationBrowser(activity) }
                loginStep("custom_tab_launch") {
                    val tab = CustomTabsIntent.Builder().setShowTitle(true).build()
                    tab.intent.setPackage(provider)
                    tab.launchUrl(activity, Uri.parse(authorizeUrl))
                }
            }

            val code = callbackServer.awaitCode()
            val exchanged = platformRequest(
                "auth_exchange",
                JSONObject()
                    .put("code", code)
                    .put("code_verifier", verifier)
                    .put("redirect_uri", callbackServer.redirectUri)
                    .put("device_id", credentials.deviceId())
                    .put("device_model", "android-${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
                    .put("os_version", Build.VERSION.RELEASE.orEmpty()),
            )
            requirePlatformUrl(exchanged.getString("authorized_url"), AUTHORIZED_PATH)
            val token = exchanged.getString("token")
            require(token.isNotBlank() && token.length <= MAX_TOKEN_LENGTH)
            currentCoroutineContext().ensureActive()
            if (callbackServer.isExpired()) throw SocketTimeoutException()
            val operation = currentCoroutineContext()
            withContext(Dispatchers.IO) {
                operation.ensureActive()
                if (callbackServer.isExpired()) throw SocketTimeoutException()
                if (!credentials.saveGrant(generation, token, operation)) throw CancellationException("Login superseded")
            }
        } catch (cancelled: CancellationException) {
            callbackServer.close()
            withContext(NonCancellable + Dispatchers.IO) {
                credentials.cancelLogin(generation)
                cancelAttempt(authorizeId, verifier)
            }
            throw cancelled
        } catch (failure: Exception) {
            cancelAttempt(authorizeId, verifier)
            throw RescueDeepSeekAccountException(classify(failure))
        } finally {
            callbackServer.close()
        }
    }

    suspend fun clearGrant() {
        withContext(Dispatchers.IO) { credentials.clearGrant() }
    }

    private suspend fun cancelAttempt(authorizeId: String?, verifier: String) {
        if (authorizeId.isNullOrBlank()) return
        withContext(Dispatchers.IO) {
            runCatching {
                platformRequest(
                    "auth_cancel",
                    JSONObject().put("authorize_id", authorizeId).put("code_verifier", verifier),
                )
            }
        }
    }

    private suspend fun platformRequest(method: String, payload: JSONObject): JSONObject =
        transport.request(method, payload)

    private fun findAuthorizationBrowser(activity: Activity): String {
        // Match both HTTPS handling and Custom Tabs support without resolving the one-time URL.
        val browserQuery = Intent(Intent.ACTION_VIEW, Uri.parse("$PLATFORM_ORIGIN$AUTHORIZE_PATH"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val packageManager = activity.packageManager
        val flags = PackageManager.MATCH_DEFAULT_ONLY
        val preferred = packageManager.resolveActivity(browserQuery, flags)?.activityInfo?.packageName
        val browserPackages = packageManager.queryIntentActivities(browserQuery, flags)
            .map { it.activityInfo.packageName }
            .distinct()
            .sortedBy { it != preferred }
        // Do not let AndroidX prepend a handler resolved against the generic http:// scheme.
        return CustomTabsClient.getPackageName(activity, browserPackages, true)
            ?: throw ActivityNotFoundException()
    }

    private inline fun <T> loginStep(stage: String, action: () -> T): T {
        try {
            return action().also { Log.i(LOG_TAG, "$stage ok") }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val category = when (failure) {
                is RescueRustAccountFailure -> failure.category
                is ActivityNotFoundException -> "activity_not_found"
                is SecurityException -> "permission_denied"
                is java.net.UnknownHostException -> "dns"
                is javax.net.ssl.SSLException -> "tls"
                is java.io.InterruptedIOException -> "timeout"
                is java.io.IOException -> "transport"
                is org.json.JSONException, is java.net.URISyntaxException, is IllegalArgumentException -> "invalid_response"
                else -> "unexpected"
            }
            // Never log a throwable, its message, an intent or any server-returned text.
            Log.w(LOG_TAG, "$stage $category")
            throw failure
        }
    }

    private fun classify(error: Exception): String = when {
        error is RescueRustAccountFailure && error.category == "rate_limit" ->
            appContext.getString(R.string.rescue_deepseek_rate_limited)
        error is RescueRustAccountFailure && error.category == "native_unavailable" ->
            appContext.getString(R.string.rescue_rust_account_unavailable)
        error is ActivityNotFoundException -> appContext.getString(R.string.rescue_deepseek_browser_unavailable)
        error is SocketTimeoutException -> "DeepSeek login timed out. Return to Rescue and try again."
        error is java.io.IOException -> "Could not connect to DeepSeek. Check the network and try again."
        else -> "DeepSeek login could not be completed. Return to Rescue and try again."
    }

    private fun randomUrlSafe(bytes: Int): String = ByteArray(bytes).also(SecureRandom()::nextBytes)
        .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private fun requirePlatformUrl(value: String, path: String): String {
        val uri = URI(value)
        require(uri.scheme.equals("https", true) && uri.host.equals(PLATFORM_HOST, true)) {
            "DeepSeek returned an unexpected authorization URL"
        }
        require(uri.userInfo == null && (uri.port == -1 || uri.port == 443) && uri.rawPath == path && uri.fragment == null) {
            "DeepSeek returned an invalid authorization URL"
        }
        return uri.toASCIIString()
    }

    private class LoopbackOAuthCallbackServer(private val expectedState: String) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private var deadlineMs = SystemClock.elapsedRealtime() + DEFAULT_ATTEMPT_SECONDS * 1000
        val redirectUri = "http://127.0.0.1:${server.localPort}/oauth/callback"

        fun setDeadline(value: Long) { deadlineMs = value }
        fun isExpired(): Boolean = SystemClock.elapsedRealtime() >= deadlineMs

        suspend fun awaitCode(): String = withContext(Dispatchers.IO) {
            while (!isExpired()) {
                currentCoroutineContext().ensureActive()
                server.soTimeout = minOf(1000, (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(1).toInt())
                try {
                    val code = server.accept().use { socket ->
                        try { readCallback(socket) } catch (_: java.io.IOException) { null }
                    }
                    if (code != null && !isExpired()) return@withContext code
                } catch (_: SocketTimeoutException) {
                    continue
                }
            }
            throw SocketTimeoutException("DeepSeek authorization expired")
        }

        private fun readCallback(socket: Socket): String? {
            socket.soTimeout = 1000
            val deadline = minOf(deadlineMs, SystemClock.elapsedRealtime() + 3000)
            val input = socket.getInputStream().buffered()
            var bytesRead = 0
            fun readLine(): String? {
                val line = StringBuilder()
                while (bytesRead++ < MAX_REQUEST_BYTES && SystemClock.elapsedRealtime() < deadline) {
                    val byte = input.read()
                    if (byte == '\n'.code) return line.toString().removeSuffix("\r")
                    if (byte < 0 || byte > 127) return null
                    line.append(byte.toChar())
                }
                return null
            }
            val requestLine = readLine() ?: return null
            val headers = mutableListOf<String>()
            while (true) {
                val header = readLine() ?: return null
                if (header.isEmpty()) break
                if (header.substringBefore(':').equals("host", ignoreCase = true)) {
                    headers.add(header.substringAfter(':').trim())
                }
            }
            if (headers != listOf("127.0.0.1:${server.localPort}")) return null
            if (!requestLine.startsWith("GET /oauth/callback?") || !requestLine.endsWith(" HTTP/1.1")) {
                reply(socket, 400, "Invalid callback"); return null
            }
            val target = requestLine.substringAfter("GET ").substringBefore(" HTTP/1.1")
            val uri = runCatching { URI("http://127.0.0.1$target") }.getOrNull()
            if (uri?.path != "/oauth/callback") {
                reply(socket, 404, "Not found"); return null
            }
            val code = validatedRescueCallbackCode(uri.rawQuery, expectedState)
            if (code == null) {
                reply(socket, 400, "Invalid authorization response"); return null
            }
            reply(socket, 200, "Authorization returned. You can go back to Rescue.")
            return code
        }

        private fun reply(socket: Socket, code: Int, text: String) {
            val body = "<!doctype html><meta charset=utf-8><meta name=referrer content=no-referrer><title>Rescue</title><p>$text</p>".toByteArray(Charsets.UTF_8)
            val reason = if (code == 200) "OK" else if (code == 404) "Not Found" else "Bad Request"
            val output = BufferedOutputStream(socket.getOutputStream())
            output.write("HTTP/1.1 $code $reason\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }

        override fun close() { runCatching { server.close() } }

        companion object {
            private const val MAX_REQUEST_BYTES = 16_384
        }
    }

    companion object {
        private const val LOG_TAG = "RescueDeepSeekAuth"
        private const val PLATFORM_HOST = "platform.deepseek.com"
        private const val PLATFORM_ORIGIN = "https://platform.deepseek.com"
        private const val AUTHORIZE_PATH = "/dsh/authorize"
        private const val AUTHORIZED_PATH = "/dsh/authorized"
        private const val DEFAULT_ATTEMPT_SECONDS = 600L
        private const val MAX_ATTEMPT_SECONDS = 600L
        private const val MAX_TOKEN_LENGTH = 16_384
    }
}

/** The listener checks Host and path before this constant-time state and one-code check. */
internal fun validatedRescueCallbackCode(raw: String?, expectedState: String): String? {
    if (raw.isNullOrEmpty()) return null
    val entries = try {
        raw.split('&').map { part ->
            val key = java.net.URLDecoder.decode(part.substringBefore('='), Charsets.UTF_8.name())
            val value = java.net.URLDecoder.decode(part.substringAfter('=', ""), Charsets.UTF_8.name())
            key to value
        }
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (entries.size != 2 || entries.map { it.first }.toSet() != setOf("code", "state")) return null
    val query = entries.toMap()
    val code = query["code"]?.takeIf { it.isNotBlank() && it.length <= 4096 } ?: return null
    val state = query.getValue("state")
    return code.takeIf { MessageDigest.isEqual(state.toByteArray(Charsets.UTF_8), expectedState.toByteArray(Charsets.UTF_8)) }
}

class RescueDeepSeekAccountException(message: String) : IllegalStateException(message)
