package com.ai.assistance.operit.rescue.account

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class AccountInstallationFenceTest {
    @Test fun restoreRevokesCachedEpochAcrossObjectsAndRejectsOldCommit() {
        val dir = Files.createTempDirectory("account-fence-test").toFile()
        val file = java.io.File(dir, "epoch")
        val oldProcess = AccountInstallationFence(file)
        val restorer = AccountInstallationFence(file)
        val oldEpoch = oldProcess.locked { state, _ -> state.epoch }
        restorer.beginRestore()
        oldProcess.locked { state, _ ->
            assertTrue(state.restoring)
            assertNotEquals(oldEpoch, state.epoch)
        }
        restorer.endRestore()
        AccountInstallationFence(file).locked { state, _ ->
            assertFalse(state.restoring)
            assertNotEquals(oldEpoch, state.epoch)
        }
    }

    @Test fun failedRestoreStillInvalidatesPreviousEpoch() {
        val file = Files.createTempDirectory("account-restore-failure").resolve("epoch").toFile()
        val fence = AccountInstallationFence(file)
        val old = fence.locked { state, _ -> state.epoch }
        try {
            fence.beginRestore()
            throw java.io.IOException("controlled restore failure")
        } catch (_: java.io.IOException) {
            // Production finally completes restore while keeping the new epoch.
        } finally { fence.endRestore() }
        fence.locked { state, _ -> assertNotEquals(old, state.epoch) }
    }
}
