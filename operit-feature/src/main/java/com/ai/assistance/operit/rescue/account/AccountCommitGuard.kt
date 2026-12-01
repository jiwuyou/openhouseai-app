package com.ai.assistance.operit.rescue.account

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.ensureActive

/** Serializes login commits and revocation across credential-store instances in one process. */
internal class AccountCommitGuard {
    private var activeAttempt: Any? = null
    private var committedAttempt: Any? = null
    private var restoring = false

    @Synchronized fun begin(): Any {
        check(!restoring) { "Account login is unavailable during snapshot restore" }
        return Any().also { activeAttempt = it }
    }

    @Synchronized fun beginRestore(clear: () -> Unit) {
        restoring = true
        activeAttempt = null
        committedAttempt = null
        clear()
    }

    @Synchronized fun endRestore() {
        activeAttempt = null
        committedAttempt = null
        restoring = false
    }

    @Synchronized fun commit(
        attempt: Any,
        operation: CoroutineContext = EmptyCoroutineContext,
        write: () -> Unit,
    ): Boolean {
        if (attempt !== activeAttempt) return false
        operation.ensureActive()
        write()
        committedAttempt = attempt
        return true
    }

    @Synchronized fun cancel(attempt: Any, clear: () -> Unit) {
        if (activeAttempt === attempt) activeAttempt = null
        if (committedAttempt === attempt) {
            clear()
            committedAttempt = null
        }
    }

    @Synchronized fun revokeIf(matches: () -> Boolean, clear: () -> Unit) {
        if (!matches()) return
        activeAttempt = null
        clear()
    }

    @Synchronized fun revoke(clear: () -> Unit) {
        activeAttempt = null
        clear()
    }
}
