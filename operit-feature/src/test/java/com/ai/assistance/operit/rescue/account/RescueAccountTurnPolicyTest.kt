package com.ai.assistance.operit.rescue.account

import com.ai.assistance.operit.rescue.pi.RescueModelConfigurationException
import com.ai.assistance.operit.rescue.pi.RescueModelConfigurationIssue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RescueAccountTurnPolicyTest {
    @Test fun selectedAndAuthorizedAccountSkipsBothLegacyModelLoadsAndUsesCatalogModel() = runBlocking {
        var grantChecks = 0
        var legacyLoads = 0
        val noOriginalConfig: suspend () -> String = {
            legacyLoads++
            throw originalConfigMissing
        }
        val requiredGrant: suspend () -> Unit = { grantChecks++ }
        // Both preparation and dispatch use this resolver; the nullable configured result pins the route.
        val context = resolveRescueAccountOrConfigured(true, requiredGrant, noOriginalConfig)
        val turn = resolveRescueAccountOrConfigured(context == null, requiredGrant, noOriginalConfig)
        val model = if (turn == null) selectRescueAccountModel(listOf("account-catalog-only")) else turn
        assertEquals("account-catalog-only", model)
        assertEquals(2, grantChecks)
        assertEquals(0, legacyLoads)
    }

    @Test fun missingOrExpiredGrantFailsWithoutLoadingConfiguredModel() = runBlocking {
        val notAuthorized = RescueDeepSeekAccountException("sign in required")
        val issue = runCatching {
            resolveRescueAccountOrConfigured(true, { throw notAuthorized }, { error("legacy fallback") })
        }.exceptionOrNull()
        assertSame(notAuthorized, issue)
    }

    @Test fun configuredModeStillChecksItsOwnRegistryAndNeverChecksAccountGrant() = runBlocking {
        val issue = runCatching {
            resolveRescueAccountOrConfigured(false, { error("must not consult account") }, { throw originalConfigMissing })
        }.exceptionOrNull()
        assertSame(originalConfigMissing, issue)
        assertEquals("configured", resolveRescueAccountOrConfigured(false, { error("unexpected") }, { "configured" }))
    }

    @Test fun modelPreferenceNeverInventsAnUnavailableAccountModel() {
        val models = listOf("account-model", "deepseek-v4-pro")
        assertEquals("deepseek-v4-pro", selectRescueAccountModel(models))
        assertTrue(selectRescueAccountModel(listOf("only-offered")) in listOf("only-offered"))
        assertNull(selectRescueAccountModel(emptyList()))
    }

    private val originalConfigMissing = RescueModelConfigurationException(
        RescueModelConfigurationIssue.EMPTY_REGISTRY,
        "missing legacy config fixture",
    )
}
