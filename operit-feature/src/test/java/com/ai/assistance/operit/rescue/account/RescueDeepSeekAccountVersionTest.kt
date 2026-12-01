package com.ai.assistance.operit.rescue.account

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class RescueDeepSeekAccountVersionTest {
    @Test fun authorizationRequestUsesHostApkVersionIncludingBuildOverride() {
        val context = RuntimeEnvironment.getApplication()
        val hostPackage = shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName)
        val transport = RescueRustAccountTransport(context)
        for (version in listOf("0.118.122", "0.118.123-rc.1+local")) {
            hostPackage.versionName = version
            val input = transport.clientIdentity(JSONObject())
            assertEquals(version, input.getString("version"))
            assertEquals(0, input.getJSONObject("value").length())
        }
    }

    @Test fun missingHostVersionDoesNotUseAFabricatedVersion() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).versionName = null
        val transport = RescueRustAccountTransport(context)
        assertThrows(IllegalStateException::class.java) {
            transport.clientIdentity(JSONObject())
        }
    }
}
