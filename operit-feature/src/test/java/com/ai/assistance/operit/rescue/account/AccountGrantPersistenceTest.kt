package com.ai.assistance.operit.rescue.account

import org.junit.Assert.*
import org.junit.Test

class AccountGrantPersistenceTest {
    @Test fun rebuiltStoreReadsPreviouslySavedGrant() {
        var disk: String? = null
        fun rebuild() = AccountGrantPersistence({ disk }, { disk = it; true })
        rebuild().save("fixture-grant")
        assertEquals("fixture-grant", rebuild().token())
        rebuild().clear()
        assertNull(rebuild().token())
    }

    @Test fun unfinishedLoginDoesNotPersistGrant() {
        var disk: String? = null
        val guard = AccountCommitGuard()
        guard.begin()
        val rebuilt = AccountGrantPersistence({ disk }, { disk = it; true })
        assertNull(rebuilt.token())
    }

    @Test fun failedWriteIsReported() {
        val store = AccountGrantPersistence({ null }, { false })
        try {
            store.save("fixture")
            fail("Failed storage write was accepted")
        } catch (_: IllegalStateException) {
            assertNull(store.token())
        }
    }
}
