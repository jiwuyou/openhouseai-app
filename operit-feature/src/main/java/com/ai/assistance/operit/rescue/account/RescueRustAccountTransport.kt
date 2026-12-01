package com.ai.assistance.operit.rescue.account

import android.content.Context
import androidx.annotation.Keep
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.single
import org.json.JSONObject

/** Only private account code uses this bridge; no frames are forwarded to the UI or logs. */
@Keep
private object RescueRustAccountNative {
    init { System.loadLibrary("wuxianpi_rescue") }
    external fun start(id: String, operation: String, value: String): Boolean
    external fun poll(id: String): String?
    external fun close(id: String)
}

internal class RescueRustAccountFailure(val category: String) : IllegalStateException()

internal class RescueRustAccountTransport(context: Context) {
    private val appContext = context.applicationContext

    @Suppress("DEPRECATION") // Also works on API 26–32.
    internal fun clientIdentity(value: JSONObject): JSONObject {
        val version = appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
            ?.takeIf(String::isNotBlank) ?: throw RescueRustAccountFailure("bad_client_version")
        val language = if (Locale.getDefault().language.equals("zh", true)) "zh_CN" else "en_US"
        return JSONObject().put("version", version).put("locale", language)
            .put("offset", TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000)
            .put("value", value)
    }

    suspend fun request(operation: String, value: JSONObject): JSONObject = flow {
        collectOperation(operation, value, text = { throw RescueRustAccountFailure("invalid_response") }) { emit(it) }
    }.flowOn(Dispatchers.IO).single()

    private suspend fun collectOperation(
        operation: String,
        value: JSONObject,
        text: suspend (String) -> Unit,
        result: suspend (JSONObject) -> Unit,
    ) {
        val id = UUID.randomUUID().toString()
        val input = clientIdentity(value).toString()
        currentCoroutineContext().ensureActive()
        var started = false
        try {
            started = RescueRustAccountNative.start(id, operation, input)
            if (!started) throw RescueRustAccountFailure("native_unavailable")
            while (true) {
                currentCoroutineContext().ensureActive()
                val frame = RescueRustAccountNative.poll(id) ?: throw RescueRustAccountFailure("native_closed")
                if (frame.isEmpty()) { delay(40); continue }
                val event = try { JSONObject(frame) } catch (_: org.json.JSONException) {
                    throw RescueRustAccountFailure("invalid_response")
                }
                when (event.optString("type")) {
                    "text" -> text(event.opt("text") as? String ?: throw RescueRustAccountFailure("invalid_response"))
                    "result" -> {
                        result(event.optJSONObject("value") ?: throw RescueRustAccountFailure("invalid_response"))
                        return
                    }
                    "error" -> throw RescueRustAccountFailure(event.optString("category").takeIf { it in safeErrors }
                        ?: "native_closed")
                    else -> throw RescueRustAccountFailure("invalid_response")
                }
            }
        } catch (_: LinkageError) {
            throw RescueRustAccountFailure("native_unavailable")
        } finally {
            if (started) RescueRustAccountNative.close(id)
        }
    }

    private companion object {
        val safeErrors = setOf("bad_client_version", "network_error", "invalid_request", "session_expired",
            "invalid_response", "quota", "upstream_error", "rate_limit", "stream_interrupted", "empty_reply",
            "native_closed", "cancelled", "no_models")
    }
}
