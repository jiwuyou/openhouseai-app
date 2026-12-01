package com.ai.assistance.operit.rescue.account

/** Grant persistence logic; Android supplies the encrypted preferences backend. */
internal class AccountGrantPersistence(
    private val read: () -> String?,
    private val write: (String?) -> Boolean,
) {
    fun token(): String? = read()?.takeIf(String::isNotBlank)
    fun save(token: String) {
        require(token.isNotBlank())
        check(write(token)) { "Could not persist account credentials" }
    }
    fun clear() {
        check(write(null)) { "Could not remove account credentials" }
    }
}
