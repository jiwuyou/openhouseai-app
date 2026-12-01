package com.ai.assistance.operit.rescue.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RescueCallbackValidationTest {
    @Test fun acceptsExactlyOneCodeForThisAttempt() {
        assertEquals("example+code", validatedRescueCallbackCode("state=current&code=example%2Bcode", "current"))
    }

    @Test fun rejectsForeignMalformedAndAmbiguousCallbackQueries() {
        for (raw in listOf(null, "state=old&code=example", "state=current&code=", "state=%ZZ&code=x",
            "state=current&state=old&code=x", "state=current&code=x&%63ode=y", "state=current&code=x&other=y",
            "state=current&code=" + "x".repeat(4097))) {
            assertNull(validatedRescueCallbackCode(raw, "current"))
        }
    }
}
