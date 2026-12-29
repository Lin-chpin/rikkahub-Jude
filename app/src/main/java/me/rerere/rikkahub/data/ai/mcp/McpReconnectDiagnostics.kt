package me.rerere.rikkahub.data.ai.mcp

import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.rikkahub.data.ai.mcp.transport.StreamableHttpError

internal fun recordMcpReconnect(stage: String, attempt: Int, error: Throwable? = null) {
    DiagnosticLogStore.record(DiagnosticEventKind.MCP_RECONNECT, buildMap {
        put(DiagnosticField.STAGE, DiagnosticValue.EnumValue(stage))
        put(DiagnosticField.RECONNECT_ATTEMPT_NUM, DiagnosticValue.NumberValue(attempt.toLong()))
        if (error != null) putMcpFailure(error)
    })
}

internal fun MutableMap<DiagnosticField, DiagnosticValue>.putMcpFailure(error: Throwable) {
    put(DiagnosticField.ERROR_CLASS, DiagnosticValue.EnumValue(error.javaClass.simpleName))
    generateSequence(error) { it.cause }.take(8).filterIsInstance<StreamableHttpError>()
        .firstNotNullOfOrNull { it.code }?.let {
            put(DiagnosticField.HTTP_STATUS, DiagnosticValue.NumberValue(it.toLong()))
        }
}
