package com.ai.assistance.operit.rescue.account

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Private model discovery; account turns are streamed by Pi through the shared Rust bridge. */
internal class RescueDeepSeekAccountInference(context: Context) {
    private val credentials by lazy { RescueDeepSeekAccountCredentialStore(context.applicationContext) }
    private val transport = RescueRustAccountTransport(context.applicationContext)

    suspend fun models(): List<RescueAccountCatalogModel> = usingGrant { token ->
        val result = try {
            transport.request("models", JSONObject().put("token", token))
        } catch (failure: RescueRustAccountFailure) {
            if (failure.category == "no_models") return@usingGrant emptyList()
            throw failure
        }
        val models = result.getJSONArray("models")
        (0 until models.length()).map { index ->
            val row = models.getJSONObject(index)
            RescueAccountCatalogModel(row.getString("id"), row.getString("name"))
        }
    }

    private suspend fun <T> usingGrant(block: suspend (String) -> T): T {
        val grant = withContext(Dispatchers.IO) { credentials.token() }
            ?: throw RescueDeepSeekAccountException("请先在维修助手中登录 DeepSeek 账号。")
        try {
            return block(grant)
        } catch (failure: RescueRustAccountFailure) {
            val message = when (failure.category) {
                "session_expired" -> {
                    withContext(Dispatchers.IO) { credentials.clearRejectedGrant(grant) }
                    "DeepSeek 账号会话已失效，请重新登录。"
                }
                "quota" -> "DeepSeek 账号额度不足，未完成对话。"
                "rate_limit" -> "DeepSeek 暂时限制了请求，请稍后再试。"
                "native_unavailable" -> "本机 Rust 账号引擎不可用。"
                "no_models" -> "DeepSeek 账号没有可用的文字模型。"
                else -> "DeepSeek 账号请求未完成。"
            }
            throw RescueDeepSeekAccountException(message)
        }
    }
}
