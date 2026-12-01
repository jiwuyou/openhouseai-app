package com.ai.assistance.operit.rescue.pi

import android.content.ContextWrapper
import com.ai.assistance.operit.host.OperitHostOperationResult
import com.ai.assistance.operit.host.setup.TestOperitHostOperations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RescueRuntimeStatusDispatcherTest {
    @Test fun probesInstalledOperationOnceWithoutRestartingAndPreservesUnreachableState() = runBlocking {
        var probes = 0
        val host = object : TestOperitHostOperations() {
            override suspend fun runtimeStatus(): OperitHostOperationResult {
                probes++
                return OperitHostOperationResult(
                    success = false,
                    details = JSONObject().put("target", "openhouse_wuxianpi_node").put("state", "unreachable"),
                    message = "Business runtime unreachable",
                )
            }
            override suspend fun restartRuntime() = error("status check must not start or restart the runtime")
        }
        val completion = RescueToolDispatcher(ContextWrapper(null), { host }).execute(
            RescueToolCatalog.default(), "runtime_status", JSONObject(), onUpdate = {},
        )
        assertEquals(1, probes)
        assertTrue(completion.isError)
        assertFalse(completion.userActionRequired)
        assertEquals("unreachable", JSONObject(completion.content).getString("state"))
        assertEquals("Business runtime unreachable", completion.error)
    }

    @Test fun dispatcherDoesNotTurnCancellationIntoAToolResult() = runBlocking {
        val host = object : TestOperitHostOperations() {
            override suspend fun runtimeStatus(): OperitHostOperationResult = throw CancellationException("fixture-cancelled")
        }
        try {
            RescueToolDispatcher(ContextWrapper(null), { host }).execute(
                RescueToolCatalog.default(), "runtime_status", JSONObject(), onUpdate = {},
            )
            fail("Expected cancellation to propagate")
        } catch (cancelled: CancellationException) {
            assertEquals("fixture-cancelled", cancelled.message)
        }
    }
}
