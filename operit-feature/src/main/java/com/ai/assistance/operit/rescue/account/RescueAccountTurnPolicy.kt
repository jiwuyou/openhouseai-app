package com.ai.assistance.operit.rescue.account

/** The selected account route never loads a configured model, even when its grant is missing. */
internal suspend fun <T : Any> resolveRescueAccountOrConfigured(
    useAccount: Boolean,
    requireGrant: suspend () -> Unit,
    loadConfigured: suspend () -> T,
): T? {
    if (!useAccount) return loadConfigured()
    requireGrant()
    return null // Account turns have no legacy model config or context budget.
}

internal fun selectRescueAccountModel(models: List<String>): String? =
    listOf("deepseek-flash", "deepseek-v4-flash", "deepseek-v4-pro").firstOrNull(models::contains)
        ?: models.firstOrNull()
