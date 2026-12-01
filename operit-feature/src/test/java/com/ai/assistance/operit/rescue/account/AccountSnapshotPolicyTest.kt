package com.ai.assistance.operit.rescue.account

import org.junit.Assert.*
import org.junit.Test

class AccountSnapshotPolicyTest {
    @Test fun accountPreferencesAndBackupVariantsAreExcluded() {
        listOf("rescue_deepseek_account_secure.xml", "rescue_deepseek_account_secure.xml.bak", "rescue_model_route.xml").forEach {
            assertTrue(AccountSnapshotPolicy.excludesPreference(it))
            assertTrue(AccountSnapshotPolicy.excludesEntry("payload/shared_prefs/$it"))
            assertTrue(AccountSnapshotPolicy.excludesEntry("payload/shared_prefs/./$it"))
        }
        assertFalse(AccountSnapshotPolicy.excludesEntry("payload/shared_prefs/ordinary.xml"))
    }
}
