package com.ai.assistance.operit.pi

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AccountWireDiagnosticTest {
    @Test fun onlyFixedFieldsAndValidatedIntegerReachLogs() {
        val event = JSONObject("""{"leg":"tool_continuation","phase":"before_stream","category":"upstream_error","httpStatus":400,"body":"fixture-private","url":"fixture-private","arg":"fixture-private"}""")
        assertEquals("leg=tool_continuation phase=before_stream category=upstream_error http=400", accountWireDiagnosticLine(event))
        assertNull(accountWireDiagnosticLine(event.put("httpStatus", "400")))
        assertNull(accountWireDiagnosticLine(event.put("httpStatus", 700)))
        assertNull(accountWireDiagnosticLine(event.put("httpStatus", 400).put("category", "fixture-private")))
        assertNull(accountWireDiagnosticLine(event.put("category", "stream_failed")))
        assertEquals("leg=tool_continuation phase=stream category=stream_failed http=200",
            accountWireDiagnosticLine(event.put("phase", "stream").put("httpStatus", 200)))
    }

    @Test fun networkFailureHasNoFabricatedHttpStatus() {
        val event = JSONObject("""{"leg":"request","phase":"before_stream","category":"connect_failed","httpStatus":null}""")
        assertEquals("leg=request phase=before_stream category=connect_failed http=-", accountWireDiagnosticLine(event))
    }
}
