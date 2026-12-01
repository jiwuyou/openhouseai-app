package com.ai.assistance.operit.pi

import org.json.JSONObject

internal fun accountWireDiagnosticLine(event: JSONObject): String? {
    val leg = event.opt("leg") as? String ?: return null
    if (leg != "request" && leg != "tool_continuation") return null
    val phase = event.opt("phase") as? String ?: return null
    val category = event.opt("category") as? String ?: return null
    val allowed = when (phase) {
        "before_stream" -> category in beforeStreamCategories
        "stream" -> category == "stream_failed"
        else -> false
    }
    if (!allowed) return null
    val status = when (val code = event.opt("httpStatus")) {
        null, JSONObject.NULL -> "-"
        is Int -> code.takeIf { it in 100..599 }?.toString() ?: return null
        else -> return null
    }
    return "leg=$leg phase=$phase category=$category http=$status"
}

private val beforeStreamCategories = setOf(
    "invalid_request", "headers_timeout", "connect_failed", "transport_failed", "transport_ended",
    "session_expired", "quota", "rate_limit", "upstream_error",
)
