package com.ai.assistance.operit.pi

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.rescue.account.RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID

/** An already persisted, unambiguous legacy text message used only to create a new Pi file. */
data class LegacyRescueAccountMessage internal constructor(val role: String, val content: String, val timestamp: Long)

/** Never infer ownership for imported, partial, mixed-provider, or branched history. */
internal fun legacyRescueAccountSeed(history: List<ChatMessage>): List<LegacyRescueAccountMessage> {
    if (history.isEmpty() || history.size % 2 != 0) return emptyList()
    if (!history.zipWithNext().all { (a, b) -> a.timestamp < b.timestamp }) return emptyList()
    if (history.any {
            it.content.isBlank() || it.contentStream != null || it.isVariantPreview || it.variantCount != 1 ||
                it.selectedVariantIndex != 0 || it.displayMode != ChatMessageDisplayMode.NORMAL
        }) return emptyList()
    if (!history.chunked(2).all { (user, assistant) ->
            user.sender == "user" && assistant.sender == "ai" &&
                assistant.provider == RESCUE_DEEPSEEK_ACCOUNT_PROVIDER_ID && assistant.modelName.isNotBlank()
        }) return emptyList()
    return history.map {
        LegacyRescueAccountMessage(if (it.sender == "ai") "assistant" else "user", it.content, it.timestamp)
    }
}
