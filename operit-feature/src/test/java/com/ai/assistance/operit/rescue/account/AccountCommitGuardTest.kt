package com.ai.assistance.operit.rescue.account

import org.junit.Assert.*
import org.junit.Test

class AccountCommitGuardTest {
    @Test fun cancellationDuringWriteClearsCommittedGrantBeforeCleanupReturns() {
        val guard = AccountCommitGuard()
        val attempt = guard.begin()
        val job = kotlinx.coroutines.Job()
        var grant: String? = null
        guard.commit(attempt, job) {
            job.cancel()
            grant = "written-during-cancellation"
        }
        guard.cancel(attempt) { grant = null }
        assertNull(grant)
        assertFalse(guard.commit(attempt) { fail("Cancelled login wrote again") })
    }

    @Test fun cancellingCommittedAttemptRemovesOnlyItsGrant() {
        val guard = AccountCommitGuard()
        val attempt = guard.begin()
        var grant: String? = null
        guard.commit(attempt) { grant = "first" }
        guard.cancel(attempt) { grant = null }
        assertNull(grant)
        assertFalse(guard.commit(attempt) { grant = "late" })
    }

    @Test fun cancellingOldAttemptPreservesNewCommittedGrant() {
        val guard = AccountCommitGuard()
        val old = guard.begin()
        var grant: String? = null
        guard.commit(old) { grant = "old" }
        val current = guard.begin()
        guard.commit(current) { grant = "new" }
        guard.cancel(old) { grant = null }
        assertEquals("new", grant)
    }

    @Test fun logoutClearsAnAlreadyStartedWriteBeforeReturning() {
        val guard = AccountCommitGuard()
        val attempt = guard.begin()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val revoked = java.util.concurrent.CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        var grant: String? = null
        val writer = Thread {
            try {
                guard.commit(attempt) {
                    entered.countDown()
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    grant = "fixture"
                }
            } catch (error: Throwable) { failure.set(error) }
        }
        val logout = Thread {
            try { guard.revoke { grant = null } }
            catch (error: Throwable) { failure.set(error) }
            finally { revoked.countDown() }
        }
        try {
            writer.start()
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            logout.start()
        } finally {
            release.countDown()
            writer.join(5000)
            if (logout.state != Thread.State.NEW) logout.join(5000)
        }
        assertFalse(writer.isAlive)
        assertFalse(logout.isAlive)
        assertTrue(revoked.await(1, java.util.concurrent.TimeUnit.SECONDS))
        assertNull(failure.get())
        assertNull(grant)
        assertFalse(guard.commit(attempt) { grant = "late" })
    }

    @Test fun cancelledOperationCannotEnterProductionCommit() {
        val guard = AccountCommitGuard()
        val attempt = guard.begin()
        val job = kotlinx.coroutines.Job()
        job.cancel()
        var writes = 0
        try {
            guard.commit(attempt, job) { writes++ }
            fail("Cancelled operation committed")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(0, writes)
        }
    }

    @Test fun rebuiltGuardRejectsAttemptFromPreviousOwner() {
        val previous = AccountCommitGuard()
        val old = previous.begin()
        val rebuilt = AccountCommitGuard()
        rebuilt.begin()
        assertFalse(rebuilt.commit(old) { fail("Previous owner's attempt restored") })
    }

    @Test fun logoutRejectsAnOlderLoginCommit() {
        val guard = AccountCommitGuard()
        val attempt = guard.begin()
        var grant: String? = "previous"
        guard.revoke { grant = null }
        assertFalse(guard.commit(attempt) { grant = "late" })
        assertNull(grant)
    }

    @Test fun newerAttemptSupersedesOlderAttempt() {
        val guard = AccountCommitGuard()
        val old = guard.begin()
        val current = guard.begin()
        var writes = 0
        assertFalse(guard.commit(old) { writes++ })
        assertTrue(guard.commit(current) { writes++ })
        assertEquals(1, writes)
    }

    @Test fun staleRejectionDoesNotInvalidateNewLogin() {
        val guard = AccountCommitGuard()
        val current = guard.begin()
        var cleared = false
        guard.revokeIf({ false }) { cleared = true }
        assertFalse(cleared)
        assertTrue(guard.commit(current) {})
    }

    @Test fun matchingRejectionInvalidatesPendingLogin() {
        val guard = AccountCommitGuard()
        val attempt = guard.begin()
        var cleared = false
        guard.revokeIf({ true }) { cleared = true }
        assertTrue(cleared)
        assertFalse(guard.commit(attempt) { fail("Revoked attempt wrote credentials") })
    }
}
