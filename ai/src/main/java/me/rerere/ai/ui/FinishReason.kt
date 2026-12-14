package me.rerere.ai.ui

// A missing terminal frame is not evidence that the server stopped a reply.
fun abnormalFinishReason(value: String?): String? = when (val code = value?.trim()?.uppercase()) {
    null, "", "UNKNOWN", "NULL", "STOP", "END_TURN", "STOP_SEQUENCE", "TOOL_USE", "TOOL_CALLS",
    "FUNCTION_CALL", "COMPLETED", "FINISH_REASON_UNSPECIFIED" -> null
    "SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT",
    "CONTENT_FILTER", "REFUSAL", "MAX_TOKENS", "LENGTH", "MAX_OUTPUT_TOKENS", "RECITATION", "LANGUAGE",
    "MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL", "TOO_MANY_TOOL_CALLS", "MISSING_THOUGHT_SIGNATURE",
    "IMAGE_RECITATION", "IMAGE_OTHER", "NO_IMAGE", "INSUFFICIENT_SYSTEM_RESOURCE", "MODEL_CONTEXT_WINDOW_EXCEEDED",
    "PAUSE_TURN", "ERROR" -> code
    else -> "OTHER"
}
