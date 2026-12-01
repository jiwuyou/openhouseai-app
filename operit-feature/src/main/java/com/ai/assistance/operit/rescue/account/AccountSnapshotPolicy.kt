package com.ai.assistance.operit.rescue.account

/** Account authorization is local to an installation, never a snapshot payload. */
internal object AccountSnapshotPolicy {
    fun excludesPreference(name: String): Boolean =
        name.startsWith("rescue_deepseek_account_secure") ||
            name.startsWith("rescue_model_route")

    fun excludesEntry(path: String): Boolean {
        val normalized = java.nio.file.Paths.get(path.replace('\\', '/')).normalize()
            .toString().replace('\\', '/').split('/').filter { it.isNotEmpty() }
        return normalized.zipWithNext().any { (parent, name) ->
            parent == "shared_prefs" && excludesPreference(name)
        }
    }
}
