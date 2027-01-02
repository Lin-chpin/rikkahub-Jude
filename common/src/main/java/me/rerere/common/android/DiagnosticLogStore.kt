package me.rerere.common.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

enum class DiagnosticEventKind {
    TEXT_LOG,
    HTTP_REQUEST,
    REQUEST_SEND_TIMING,
    APP_START,
    GENERATION_STAGE,
    AI_REQUEST,
    PROVIDER_FAILURE,
    COMPRESSION_STAGE,
    EMERGENT_RECALL,
    SUMMARY_OVERLAP,
    MOMENTS_REPLY,
    VOICE_CALL_FLOW,
    MINIMAX_SPEECH,
    MCP_POLLING,
    MCP_RECONNECT,
    HEARTBEAT,
    SENTINEL,
    SENTINEL_ACCESSIBILITY,
    CRASH,
    DIAGNOSTIC_BUNDLE,
}

enum class McpSessionEndReason(val code: String) {
    IDLE_15M("idle_15m"),
    MCP_SESSION_ENDED("mcp_session_ended"),
    MANUAL_END("manual_end"),
    SESSION_SWITCHED("session_switched"),
    EXPIRED_3H("expired_3h"),
}

/** Stable diagnostic codes for failed polling summaries. Never include provider or task text. */
enum class TaskSummaryError(val code: String) {
    EMPTY_MATERIAL("empty_material"),
    EMPTY_OUTPUT("empty_output"),
    MEMORY_OVERLAP("memory_overlap"),
    CONTEXT_LIMIT("context_limit"),
    PROVIDER_ERROR("provider_error"),
    STALE_RECORD("stale_record"),
    UNKNOWN("unknown"),
}

enum class DiagnosticField {
    TASK_PROMPT_TOKENS,
    TASK_CACHED_TOKENS,
    TASK_COMPLETION_TOKENS,
    TASK_TOTAL_TOKENS,
    TASK_TOOL_CALL_COUNT,
    TASK_FAILED_TOOL_COUNT,
    TASK_NOTE_COUNT,
    TASK_SUMMARY_COMPRESSED,
    TASK_SUMMARY_INPUT_LINES,
    TASK_SUMMARY_BATCH_COUNT,
    TASK_SUMMARY_RAW_LINES,
    TASK_SUMMARY_OUTPUT_LINES,
    TASK_SUMMARY_OUTPUT_CHARS,
    TASK_SUMMARY_RECOMPRESSED,
    REPLY_DELIVERED_TO_CHAT,
    REPLY_NOTIFICATION_ACTION,
    CACHE_PREFIX_SHARED,
    POLL_PROTOCOL_FORMAT,
    STALE_IMAGES_DROPPED,
    SESSION_END_REASON,
    BUFFERED_URGENT_COUNT,
    URGENT_TRIGGERED,
    SUCCESSFUL_TICKS,
    SILENT_PAUSE,
    ERROR_CATEGORY,
    LOCKED_PROJECTION_HITS,
    NEWLY_LOCKED_PROJECTIONS,
    BUDGET_OMITTED_COUNT,
    WARM_WAIT_TIMED_OUT,
    TARGET_SCOPE,
    TARGET_FALLBACK,
    SCREEN_INTERACTIVE,
    WAKELOCK_ACQUIRED,
    NETWORK_WAIT_MS,
    RETRY_ATTEMPT,
    HANDSHAKE_RETRY_ATTEMPTED,
    HANDSHAKE_RETRY_SUCCEEDED,
    HANGUP_DISMISS_MS,
    HANGUP_BACKGROUND_PERSIST_MS,
    VOICE_REPLY_TRANSCRIPT_STRIPPED,
    INLINE_TRANSLATION_ATTACHED,
    POLL_INTERVAL_SEC,
    BACKOFF_POLL_SEC,
    MIN_INFERENCE_INTERVAL_SEC,
    BUFFERED_TEXT_COUNT,
    BUFFERED_IMAGE_COUNT,
    TOOL_IMAGE_ATTACHED_COUNT,
    RECONNECT_ATTEMPT_NUM,
    HTTP_STATUS,
    HAS_MATERIAL,
    META_PRESENT,
    PROVIDER_TYPE,
    STOP_REASON,
    RESUME_TRIGGER,
    PREVIOUS_PAUSE_REASON,
    POLL_INTERVAL_SOURCE,
    MIN_INFERENCE_INTERVAL_SOURCE,
    ERROR_CLASS,
    TAG,
    STAGE,
    STATE,
    RESULT,
    REASON,
    SOURCE,
    STATUS,
    HOST,
    PATH,
    METHOD,
    STATUS_CODE,
    DURATION_MS,
    AUTH_MS,
    PAYLOAD_BUILD_MS,
    SERIALIZE_MS,
    DISPATCH_QUEUE_MS,
    DNS_MS,
    CONNECT_MS,
    TLS_MS,
    BEFORE_REQUEST_HEADERS_MS,
    REQUEST_BODY_WRITE_MS,
    CLIENT_REQUEST_BODY_END_MS,
    RESPONSE_HEADERS_WAIT_MS,
    REQUEST_START_MS,
    RESPONSE_HEADERS_MS,
    COUNT,
    SIZE_BYTES,
    MESSAGE_LENGTH,
    SPEED,
    LINE,
    MODEL_ID,
    PROVIDER,
    PROVIDER_STATUS,
    GOOGLE_ERROR_REASON,
    GOOGLE_ERROR_DOMAIN,
    PROTOCOL_PATH,
    UNKNOWN_SCHEMA_KEY,
    VIOLATION_COUNT,
    TOOL_COUNT,
    MCP_TOOL_COUNT,
    FIRST_TOKEN_MS,
    FIRST_CHUNK_MS,
    FIRST_EMITTED_TEXT_MS,
    AFTER_FIRST_TOKEN_MS,
    AUDIO_PREPARE_MS,
    AUDIO_HISTORY_HITS,
    AUDIO_HISTORY_MISSES,
    DIRECT_AUDIO_COUNT,
    AUDIO_BYTES,
    OUTPUT_TOKENS,
    SYSTEM_PROMPT_BYTES,
    HISTORY_TEXT_BYTES,
    IMAGE_BYTES,
    TOOL_DEFINITION_BYTES,
    TOOL_RESULT_BYTES,
    TURN,
    TOOL_CONTINUATION_INDEX,
    STEP_ID,
    WIRE_EVENTS,
    RESPONSE_FRAMES,
    MALFORMED_FRAMES,
    CANDIDATE_COUNT,
    EMPTY_CANDIDATE_FRAMES,
    USAGE_ONLY_FRAMES,
    RAW_PARTS,
    RAW_TEXT_PARTS,
    RAW_THOUGHT_PARTS,
    RAW_TOOL_CALLS,
    MALFORMED_TOOL_CALLS,
    PARSED_CHUNKS,
    IGNORED_FRAMES,
    PARSED_TOOL_CALLS,
    OUTPUT_PARTS,
    FINISH_REASON,
    STREAM_END,
    FAILURE_STAGE,
    VOICE_ERROR,
    TRACE_ID,
    SPEECH_OUTCOME,
    RESPONSE_FORMAT,
    PROVIDER_CODE,
    PACKET_STATUS,
    INPUT_TOKENS,
    ESTIMATED_TOKENS,
    TRIGGER_TOKENS,
    CACHED_TOKENS,
    CONVERSATION_TAG,
    TOOL_NAME,
    TOOL_EXPOSURE_MODE,
    TOOL_PROXY_ACTION,
    TOOL_SOURCE,
    EXCEPTION_TYPES,
    SERVICE_READY,
    ENABLED_BY_MANAGER,
    SETTINGS_SECURE_FOUND,
    SETTINGS_SECURE_READABLE,
}

/** Values are typed so callers cannot accidentally persist arbitrary text. */
sealed interface DiagnosticValue {
    data class EnumValue(val value: String) : DiagnosticValue
    data class NumberValue(val value: Long) : DiagnosticValue
    data class BooleanValue(val value: Boolean) : DiagnosticValue
    data class HostValue(val value: String) : DiagnosticValue
    data class PathValue(val value: String) : DiagnosticValue
    data class ProtocolPathValue(val value: String) : DiagnosticValue
    data class SchemaKeyValue(val value: String) : DiagnosticValue
    data class ModelIdValue(val value: String) : DiagnosticValue
    data class ConversationTagValue(val value: String) : DiagnosticValue
    data object NotReported : DiagnosticValue
    data class ToolNameValue(val value: String) : DiagnosticValue
    data class ExceptionTypesValue(val values: List<String>) : DiagnosticValue
}

/**
 * Private app diagnostics with a deliberately small schema and bounded disk footprint.
 * `initialize` only creates a writer; every filesystem operation is performed by its
 * single background thread, apart from the explicit crash-time `flushSync` barrier.
 */
object DiagnosticLogStore {
    private const val DIAGNOSTICS_DIRECTORY = "diagnostics"

    @Volatile
    private var writer: DiagnosticLogWriter? = null

    /** Pass the application's private `filesDir`; storage is created under `diagnostics/`. */
    fun initialize(filesDir: File) {
        val target = File(filesDir, DIAGNOSTICS_DIRECTORY)
        if (writer?.directory?.absoluteFile == target.absoluteFile) return
        synchronized(this) {
            if (writer?.directory?.absoluteFile != target.absoluteFile) {
                writer = DiagnosticLogWriter(target)
            }
        }
    }

    fun record(
        kind: DiagnosticEventKind,
        fields: Map<DiagnosticField, DiagnosticValue> = emptyMap(),
    ) {
        val cleanFields = sanitizeFields(kind, fields)
        writer?.append(
            DiagnosticRecord(
                sequence = 0,
                timestampMillis = System.currentTimeMillis(),
                kind = kind,
                fields = cleanFields,
            ),
        )
    }

    /** Persists only typed allowlisted key/value summaries, the tag and message length. */
    fun recordTextLog(tag: String, message: String) {
        val textLog = createTextLogRecord(tag, message) ?: return
        writer?.append(textLog)
    }

    fun exceptionTypes(failure: Throwable): DiagnosticValue.ExceptionTypesValue =
        DiagnosticValue.ExceptionTypesValue(failure.exceptionTypeChain())

    /** Persists only a sanitized endpoint and protocol metadata; headers and bodies are excluded. */
    fun recordHttpRequest(
        host: String,
        path: String,
        method: String,
        statusCode: Int?,
        durationMs: Long?,
        failure: Throwable? = null,
    ) {
        if (isFaviconRequest(host, path)) return
        val fields = buildMap {
            put(DiagnosticField.HOST, DiagnosticValue.HostValue(host))
            put(DiagnosticField.PATH, DiagnosticValue.PathValue(path))
            put(DiagnosticField.METHOD, DiagnosticValue.EnumValue(method))
            statusCode?.let { put(DiagnosticField.STATUS_CODE, DiagnosticValue.NumberValue(it.toLong())) }
            durationMs?.let { put(DiagnosticField.DURATION_MS, DiagnosticValue.NumberValue(it)) }
            failure?.let {
                put(DiagnosticField.EXCEPTION_TYPES, DiagnosticValue.ExceptionTypesValue(it.exceptionTypeChain()))
            }
        }
        record(DiagnosticEventKind.HTTP_REQUEST, fields)
    }

    /** Waits for queued events and forces both ring files to stable storage. */
    fun flushSync() {
        runCatching { writer?.flushSync() }
    }

    /** Waits for queued writes and returns the retained lines in chronological order. */
    fun readEventsJsonl(): String = runCatching { writer?.readEventsJsonl().orEmpty() }.getOrDefault("")
}

fun recordMiniMaxSpeech(
    trace: Long,
    outcome: String,
    format: String,
    httpStatus: Int?,
    providerCode: Int?,
    packetStatus: Int?,
    chunks: Int,
    bytes: Long,
    durationMs: Long,
) {
    DiagnosticLogStore.record(
        DiagnosticEventKind.MINIMAX_SPEECH,
        buildMap {
            put(DiagnosticField.TRACE_ID, DiagnosticValue.NumberValue(trace))
            put(DiagnosticField.SPEECH_OUTCOME, DiagnosticValue.EnumValue(outcome))
            put(DiagnosticField.RESPONSE_FORMAT, DiagnosticValue.EnumValue(format))
            httpStatus?.let { put(DiagnosticField.STATUS_CODE, DiagnosticValue.NumberValue(it.toLong())) }
            providerCode?.let { put(DiagnosticField.PROVIDER_CODE, DiagnosticValue.NumberValue(it.toLong())) }
            packetStatus?.let { put(DiagnosticField.PACKET_STATUS, DiagnosticValue.NumberValue(it.toLong())) }
            put(DiagnosticField.PARSED_CHUNKS, DiagnosticValue.NumberValue(chunks.toLong()))
            put(DiagnosticField.SIZE_BYTES, DiagnosticValue.NumberValue(bytes))
            put(DiagnosticField.DURATION_MS, DiagnosticValue.NumberValue(durationMs))
        },
    )
}

internal data class DiagnosticRecord(
    val sequence: Long,
    val timestampMillis: Long,
    val kind: DiagnosticEventKind,
    val fields: Map<DiagnosticField, JsonPrimitive>,
)

internal fun createTextLogRecord(tag: String, message: String): DiagnosticRecord? {
    val fields = buildMap {
        put(DiagnosticField.TAG, DiagnosticValue.EnumValue(tag))
        put(DiagnosticField.MESSAGE_LENGTH, DiagnosticValue.NumberValue(message.length.toLong()))
        val summary = message.take(MAX_TEXT_SCAN_LENGTH)
        putAll(extractSafeLogFields(summary))
        if (tag == "VoiceCallFlow") {
            PLAYBACK_SPEED.find(summary)?.let { put(DiagnosticField.SPEED, DiagnosticValue.EnumValue(it.groupValues[1])) }
        }
        if (tag == "InteractiveWidget") {
            SCRIPT_LINE.find(summary)?.groupValues?.get(1)?.toLongOrNull()?.let {
                put(DiagnosticField.LINE, DiagnosticValue.NumberValue(it))
            }
        }
    }
    val cleanFields = sanitizeFields(DiagnosticEventKind.TEXT_LOG, fields)
    if (cleanFields.keys.none { it !in EMPTY_TEXT_LOG_FIELDS }) return null
    return DiagnosticRecord(
        sequence = 0,
        timestampMillis = System.currentTimeMillis(),
        kind = DiagnosticEventKind.TEXT_LOG,
        fields = cleanFields,
    )
}

internal fun isFaviconRequest(host: String, path: String): Boolean {
    return isFaviconHost(host) || isFaviconPath(path)
}

internal fun isFaviconHost(host: String): Boolean {
    val normalizedHost = host.lowercase().trimEnd('.')
    return normalizedHost == "favicone.com" || normalizedHost.endsWith(".favicone.com")
}

internal fun isFaviconPath(path: String): Boolean {
    val normalizedPath = path.substringBefore('?').substringBefore('#').lowercase()
    return normalizedPath == "/favicon.ico" || normalizedPath.startsWith("/s2/favicons/")
}

private val EMPTY_TEXT_LOG_FIELDS = setOf(DiagnosticField.TAG, DiagnosticField.MESSAGE_LENGTH)

internal fun sanitizeFields(
    kind: DiagnosticEventKind,
    fields: Map<DiagnosticField, DiagnosticValue>,
): Map<DiagnosticField, JsonPrimitive> = buildMap {
    val stage = (fields[DiagnosticField.STAGE] as? DiagnosticValue.EnumValue)?.value
    val taskSummaryFailed = kind == DiagnosticEventKind.MCP_POLLING && stage == "task_summary_failed"
    if (kind == DiagnosticEventKind.MCP_RECONNECT && stage == "manual_refresh") {
        put(DiagnosticField.STAGE, JsonPrimitive("manual_refresh"))
        val result = (fields[DiagnosticField.RESULT] as? DiagnosticValue.EnumValue)?.value
        if (result == "success" || result == "failure") put(DiagnosticField.RESULT, JsonPrimitive(result))
        fields[DiagnosticField.MCP_TOOL_COUNT]?.let { value ->
            sanitizeValue(DiagnosticField.MCP_TOOL_COUNT, value, false)?.let { put(DiagnosticField.MCP_TOOL_COUNT, it) }
        }
        return@buildMap
    }
    val allowed = fieldsAllowedFor(kind)
    val toolStage = kind == DiagnosticEventKind.GENERATION_STAGE &&
        (stage == "tool_execution" || stage == "generation_summary")
    fields.forEach { (field, value) ->
        if (field !in allowed) return@forEach
        if (kind == DiagnosticEventKind.EMERGENT_RECALL || kind == DiagnosticEventKind.SUMMARY_OVERLAP) {
            val code = (value as? DiagnosticValue.EnumValue)?.value ?: return@forEach
            val valid = when (field) {
                DiagnosticField.REASON -> code in setOf("embedding_timeout", "embedding_failed", "embedding_unconfigured")
                DiagnosticField.STAGE -> code in setOf("mcp_task", "voice_call")
                DiagnosticField.RESULT -> code in setOf("rewritten", "kept_overlap")
                else -> false
            }
            if (valid) put(field, JsonPrimitive(code))
            return@forEach
        }
        if (kind == DiagnosticEventKind.COMPRESSION_STAGE) {
            val label = (value as? DiagnosticValue.EnumValue)?.value
            if (field == DiagnosticField.SOURCE) {
                if (label in setOf("manual", "pre_send_auto", "mid_turn_auto")) put(field, JsonPrimitive(label))
                return@forEach
            }
            if (field == DiagnosticField.RESULT && label in setOf("success", "failed", "cancelled")) {
                put(field, JsonPrimitive(label))
                return@forEach
            }
        }
        if (!toolStage && field in TOOL_CONTEXT_FIELDS) return@forEach
        val sanitized = sanitizeValue(field, value, taskSummaryFailed) ?: return@forEach
        if (!toolStage && field == DiagnosticField.FAILURE_STAGE && sanitized.content in TOOL_FAILURE_STAGES) return@forEach
        put(field, sanitized)
    }
}

private fun fieldsAllowedFor(kind: DiagnosticEventKind): Set<DiagnosticField> = when (kind) {
    DiagnosticEventKind.MCP_POLLING -> fieldsAllowedFor(DiagnosticEventKind.MCP_RECONNECT) + setOf(
        DiagnosticField.TASK_PROMPT_TOKENS,
        DiagnosticField.TASK_CACHED_TOKENS,
        DiagnosticField.TASK_COMPLETION_TOKENS,
        DiagnosticField.TASK_TOTAL_TOKENS,
        DiagnosticField.TASK_TOOL_CALL_COUNT,
        DiagnosticField.TASK_FAILED_TOOL_COUNT,
        DiagnosticField.TASK_NOTE_COUNT,
        DiagnosticField.TASK_SUMMARY_COMPRESSED,
        DiagnosticField.TASK_SUMMARY_INPUT_LINES,
        DiagnosticField.TASK_SUMMARY_BATCH_COUNT,
        DiagnosticField.TASK_SUMMARY_RAW_LINES,
        DiagnosticField.TASK_SUMMARY_OUTPUT_LINES,
        DiagnosticField.TASK_SUMMARY_OUTPUT_CHARS,
        DiagnosticField.TASK_SUMMARY_RECOMPRESSED,
        DiagnosticField.REPLY_DELIVERED_TO_CHAT,
        DiagnosticField.REPLY_NOTIFICATION_ACTION,
        DiagnosticField.CACHE_PREFIX_SHARED,
        DiagnosticField.POLL_PROTOCOL_FORMAT,
        DiagnosticField.STALE_IMAGES_DROPPED,
        DiagnosticField.SESSION_END_REASON,
        DiagnosticField.BUFFERED_URGENT_COUNT,
        DiagnosticField.URGENT_TRIGGERED,
        DiagnosticField.CONVERSATION_TAG,
        DiagnosticField.BACKOFF_POLL_SEC,
        DiagnosticField.RESUME_TRIGGER,
        DiagnosticField.PREVIOUS_PAUSE_REASON,
    )
    DiagnosticEventKind.MCP_RECONNECT -> setOf(
        DiagnosticField.SUCCESSFUL_TICKS,
        DiagnosticField.SILENT_PAUSE,
        DiagnosticField.ERROR_CATEGORY,
        DiagnosticField.STAGE,
        DiagnosticField.DURATION_MS,
        DiagnosticField.POLL_INTERVAL_SEC,
        DiagnosticField.MIN_INFERENCE_INTERVAL_SEC,
        DiagnosticField.BUFFERED_TEXT_COUNT,
        DiagnosticField.BUFFERED_IMAGE_COUNT,
        DiagnosticField.TOOL_IMAGE_ATTACHED_COUNT,
        DiagnosticField.RECONNECT_ATTEMPT_NUM,
        DiagnosticField.HTTP_STATUS,
        DiagnosticField.HAS_MATERIAL,
        DiagnosticField.META_PRESENT,
        DiagnosticField.PROVIDER_TYPE,
        DiagnosticField.STOP_REASON,
        DiagnosticField.POLL_INTERVAL_SOURCE,
        DiagnosticField.MIN_INFERENCE_INTERVAL_SOURCE,
        DiagnosticField.ERROR_CLASS,
    )
    DiagnosticEventKind.MINIMAX_SPEECH -> setOf(
        DiagnosticField.TRACE_ID,
        DiagnosticField.SPEECH_OUTCOME,
        DiagnosticField.RESPONSE_FORMAT,
        DiagnosticField.STATUS_CODE,
        DiagnosticField.PROVIDER_CODE,
        DiagnosticField.PACKET_STATUS,
        DiagnosticField.PARSED_CHUNKS,
        DiagnosticField.SIZE_BYTES,
        DiagnosticField.DURATION_MS,
    )
    DiagnosticEventKind.TEXT_LOG -> setOf(
        DiagnosticField.HANGUP_DISMISS_MS,
        DiagnosticField.HANGUP_BACKGROUND_PERSIST_MS,
        DiagnosticField.TAG,
        DiagnosticField.STAGE,
        DiagnosticField.STATE,
        DiagnosticField.RESULT,
        DiagnosticField.REASON,
        DiagnosticField.SOURCE,
        DiagnosticField.STATUS,
        DiagnosticField.STATUS_CODE,
        DiagnosticField.DURATION_MS,
        DiagnosticField.COUNT,
        DiagnosticField.SIZE_BYTES,
        DiagnosticField.MESSAGE_LENGTH,
        DiagnosticField.SPEED,
        DiagnosticField.LINE,
        DiagnosticField.HOST,
        DiagnosticField.PATH,
        DiagnosticField.METHOD,
        DiagnosticField.MODEL_ID,
        DiagnosticField.TOOL_NAME,
        DiagnosticField.EXCEPTION_TYPES,
    )
    DiagnosticEventKind.HTTP_REQUEST -> setOf(
        DiagnosticField.HOST,
        DiagnosticField.PATH,
        DiagnosticField.METHOD,
        DiagnosticField.STATUS_CODE,
        DiagnosticField.DURATION_MS,
        DiagnosticField.EXCEPTION_TYPES,
        DiagnosticField.MODEL_ID,
    )
    DiagnosticEventKind.APP_START -> setOf(DiagnosticField.SOURCE, DiagnosticField.DURATION_MS, DiagnosticField.COUNT)
    DiagnosticEventKind.REQUEST_SEND_TIMING -> setOf(
        DiagnosticField.STEP_ID,
        DiagnosticField.REQUEST_START_MS,
        DiagnosticField.RESPONSE_HEADERS_MS,
        DiagnosticField.PROVIDER,
        DiagnosticField.SOURCE,
        DiagnosticField.MODEL_ID,
        DiagnosticField.RESULT,
        DiagnosticField.STATUS_CODE,
        DiagnosticField.SIZE_BYTES,
        DiagnosticField.AUTH_MS,
        DiagnosticField.PAYLOAD_BUILD_MS,
        DiagnosticField.SERIALIZE_MS,
        DiagnosticField.DISPATCH_QUEUE_MS,
        DiagnosticField.DNS_MS,
        DiagnosticField.CONNECT_MS,
        DiagnosticField.TLS_MS,
        DiagnosticField.BEFORE_REQUEST_HEADERS_MS,
        DiagnosticField.REQUEST_BODY_WRITE_MS,
        DiagnosticField.CLIENT_REQUEST_BODY_END_MS,
        DiagnosticField.RESPONSE_HEADERS_WAIT_MS,
        DiagnosticField.EXCEPTION_TYPES,
    )
    DiagnosticEventKind.GENERATION_STAGE -> setOf(
        DiagnosticField.TOOL_EXPOSURE_MODE,
        DiagnosticField.TOOL_PROXY_ACTION,
        DiagnosticField.TOOL_SOURCE,
        DiagnosticField.LOCKED_PROJECTION_HITS,
        DiagnosticField.NEWLY_LOCKED_PROJECTIONS,
        DiagnosticField.BUDGET_OMITTED_COUNT,
        DiagnosticField.WARM_WAIT_TIMED_OUT,
        DiagnosticField.VOICE_REPLY_TRANSCRIPT_STRIPPED,
        DiagnosticField.INLINE_TRANSLATION_ATTACHED,
        DiagnosticField.STEP_ID,
        DiagnosticField.WIRE_EVENTS,
        DiagnosticField.RESPONSE_FRAMES,
        DiagnosticField.MALFORMED_FRAMES,
        DiagnosticField.CANDIDATE_COUNT,
        DiagnosticField.EMPTY_CANDIDATE_FRAMES,
        DiagnosticField.USAGE_ONLY_FRAMES,
        DiagnosticField.RAW_PARTS,
        DiagnosticField.RAW_TEXT_PARTS,
        DiagnosticField.RAW_THOUGHT_PARTS,
        DiagnosticField.RAW_TOOL_CALLS,
        DiagnosticField.MALFORMED_TOOL_CALLS,
        DiagnosticField.PARSED_CHUNKS,
        DiagnosticField.IGNORED_FRAMES,
        DiagnosticField.PARSED_TOOL_CALLS,
        DiagnosticField.OUTPUT_PARTS,
        DiagnosticField.FINISH_REASON,
        DiagnosticField.STREAM_END,
        DiagnosticField.FAILURE_STAGE,
        DiagnosticField.VOICE_ERROR,
        DiagnosticField.EXCEPTION_TYPES,
        DiagnosticField.TOOL_NAME,
        DiagnosticField.COUNT,
        DiagnosticField.STAGE,
        DiagnosticField.DURATION_MS,
        DiagnosticField.RESULT,
        DiagnosticField.SOURCE,
        DiagnosticField.MODEL_ID,
        DiagnosticField.FIRST_TOKEN_MS,
        DiagnosticField.FIRST_CHUNK_MS,
        DiagnosticField.FIRST_EMITTED_TEXT_MS,
        DiagnosticField.AFTER_FIRST_TOKEN_MS,
        DiagnosticField.AUDIO_PREPARE_MS,
        DiagnosticField.AUDIO_HISTORY_HITS,
        DiagnosticField.AUDIO_HISTORY_MISSES,
        DiagnosticField.DIRECT_AUDIO_COUNT,
        DiagnosticField.AUDIO_BYTES,
        DiagnosticField.OUTPUT_TOKENS,
        DiagnosticField.SYSTEM_PROMPT_BYTES,
        DiagnosticField.HISTORY_TEXT_BYTES,
        DiagnosticField.IMAGE_BYTES,
        DiagnosticField.TOOL_DEFINITION_BYTES,
        DiagnosticField.TOOL_RESULT_BYTES,
        DiagnosticField.TURN,
        DiagnosticField.TOOL_CONTINUATION_INDEX,
        DiagnosticField.INPUT_TOKENS,
        DiagnosticField.CACHED_TOKENS,
        DiagnosticField.CONVERSATION_TAG,
    )
    DiagnosticEventKind.AI_REQUEST -> setOf(
        DiagnosticField.STAGE,
        DiagnosticField.RESULT,
        DiagnosticField.SOURCE,
        DiagnosticField.MODEL_ID,
        DiagnosticField.TOOL_COUNT,
        DiagnosticField.MCP_TOOL_COUNT,
    )
    DiagnosticEventKind.PROVIDER_FAILURE -> setOf(
        DiagnosticField.SOURCE,
        DiagnosticField.PROVIDER,
        DiagnosticField.REASON,
        DiagnosticField.STATUS_CODE,
        DiagnosticField.PROVIDER_STATUS,
        DiagnosticField.GOOGLE_ERROR_REASON,
        DiagnosticField.GOOGLE_ERROR_DOMAIN,
        DiagnosticField.MODEL_ID,
        DiagnosticField.VIOLATION_COUNT,
        DiagnosticField.PROTOCOL_PATH,
        DiagnosticField.UNKNOWN_SCHEMA_KEY,
        DiagnosticField.TOOL_COUNT,
        DiagnosticField.MCP_TOOL_COUNT,
        DiagnosticField.EXCEPTION_TYPES,
    )
    DiagnosticEventKind.EMERGENT_RECALL -> setOf(DiagnosticField.REASON)
    DiagnosticEventKind.MOMENTS_REPLY -> setOf(DiagnosticField.EXCEPTION_TYPES)
    DiagnosticEventKind.SUMMARY_OVERLAP -> setOf(DiagnosticField.STAGE, DiagnosticField.RESULT)
    DiagnosticEventKind.COMPRESSION_STAGE -> setOf(
        DiagnosticField.SOURCE,
        DiagnosticField.ESTIMATED_TOKENS,
        DiagnosticField.TRIGGER_TOKENS,
        DiagnosticField.STAGE,
        DiagnosticField.STATE,
        DiagnosticField.STATUS,
        DiagnosticField.RESULT,
        DiagnosticField.REASON,
        DiagnosticField.DURATION_MS,
        DiagnosticField.COUNT,
    )
    DiagnosticEventKind.VOICE_CALL_FLOW -> setOf(
        DiagnosticField.STAGE,
        DiagnosticField.STATE,
        DiagnosticField.STATUS,
        DiagnosticField.RESULT,
        DiagnosticField.REASON,
        DiagnosticField.SOURCE,
        DiagnosticField.DURATION_MS,
        DiagnosticField.COUNT,
    )
    DiagnosticEventKind.HEARTBEAT -> fieldsAllowedFor(DiagnosticEventKind.SENTINEL) + setOf(
        DiagnosticField.SCREEN_INTERACTIVE,
        DiagnosticField.WAKELOCK_ACQUIRED,
        DiagnosticField.NETWORK_WAIT_MS,
        DiagnosticField.RETRY_ATTEMPT,
    )
    DiagnosticEventKind.SENTINEL -> setOf(
        DiagnosticField.TARGET_SCOPE,
        DiagnosticField.TARGET_FALLBACK,
        DiagnosticField.HANDSHAKE_RETRY_ATTEMPTED,
        DiagnosticField.HANDSHAKE_RETRY_SUCCEEDED,
        DiagnosticField.STAGE,
        DiagnosticField.STATE,
        DiagnosticField.STATUS,
        DiagnosticField.RESULT,
        DiagnosticField.REASON,
        DiagnosticField.SOURCE,
        DiagnosticField.DURATION_MS,
        DiagnosticField.COUNT,
        DiagnosticField.MODEL_ID,
        DiagnosticField.TOOL_NAME,
        DiagnosticField.EXCEPTION_TYPES,
    )
    DiagnosticEventKind.SENTINEL_ACCESSIBILITY -> setOf(
        DiagnosticField.STATE,
        DiagnosticField.SERVICE_READY,
        DiagnosticField.ENABLED_BY_MANAGER,
        DiagnosticField.SETTINGS_SECURE_FOUND,
        DiagnosticField.SETTINGS_SECURE_READABLE,
    )
    DiagnosticEventKind.CRASH -> setOf(
        DiagnosticField.SOURCE,
        DiagnosticField.COUNT,
        DiagnosticField.EXCEPTION_TYPES,
    )
    DiagnosticEventKind.DIAGNOSTIC_BUNDLE -> setOf(
        DiagnosticField.RESULT,
        DiagnosticField.COUNT,
        DiagnosticField.SIZE_BYTES,
    )
}

private val CONVERSATION_TAG_PATTERN = Regex("[0-9a-f]{24}")

// Polling snapshots bypass event sanitization and must use the same allowlist.
fun sanitizedMcpStopReason(code: String?): String? = when (code) {
    "mcp_disabled", "expired_3h", "consecutive_failures", "service_destroyed", "target_removed",
    "assistant_unbound", "window_unbound", "bound_window_invalid" -> code
    else -> null
}

private fun sanitizeValue(
    field: DiagnosticField,
    value: DiagnosticValue,
    taskSummaryFailed: Boolean,
): JsonPrimitive? = when (field) {
    DiagnosticField.TARGET_SCOPE -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { it == "current_chat" || it == "latest_chat" }?.let(::JsonPrimitive)
    DiagnosticField.PROVIDER_TYPE -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { it in setOf("google", "openai_chat", "openai_responses", "claude", "gemini_relay") }?.let(::JsonPrimitive)
    DiagnosticField.RESUME_TRIGGER -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { it in setOf("cold_start", "mcp_reconnected", "manual_tool_call", "assistant_rebound") }
        ?.let(::JsonPrimitive)
    DiagnosticField.PREVIOUS_PAUSE_REASON -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { it in setOf("legacy", "consecutive_failures", "expired_3h", "assistant_unbound", "silent_pause") }
        ?.let(::JsonPrimitive)
    DiagnosticField.REPLY_NOTIFICATION_ACTION -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { it in setOf("sent", "permission_denied", "disabled", "visible", "failed", "no_reply", "stale") }
        ?.let(::JsonPrimitive)
    DiagnosticField.SESSION_END_REASON -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { code -> McpSessionEndReason.entries.any { it.code == code } }?.let(::JsonPrimitive)
    DiagnosticField.STOP_REASON -> (value as? DiagnosticValue.EnumValue)?.value
        ?.let(::sanitizedMcpStopReason)?.let(::JsonPrimitive)
    DiagnosticField.POLL_PROTOCOL_FORMAT -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { it == "generic" || it == "legacy_cinema" }?.let(::JsonPrimitive)
    DiagnosticField.POLL_INTERVAL_SOURCE, DiagnosticField.MIN_INFERENCE_INTERVAL_SOURCE ->
        (value as? DiagnosticValue.EnumValue)?.value?.takeIf { it == "default" || it == "mcp_meta" }?.let(::JsonPrimitive)
    DiagnosticField.ERROR_CLASS -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { it.matches(Regex("[A-Za-z]{1,64}(Exception|Error)")) }?.let(::JsonPrimitive)
    DiagnosticField.TASK_PROMPT_TOKENS,
    DiagnosticField.TASK_CACHED_TOKENS,
    DiagnosticField.TASK_COMPLETION_TOKENS,
    DiagnosticField.TASK_TOTAL_TOKENS,
    DiagnosticField.TASK_TOOL_CALL_COUNT,
    DiagnosticField.TASK_FAILED_TOOL_COUNT,
    DiagnosticField.TASK_NOTE_COUNT,
    DiagnosticField.TASK_SUMMARY_INPUT_LINES,
    DiagnosticField.TASK_SUMMARY_BATCH_COUNT,
    DiagnosticField.TASK_SUMMARY_RAW_LINES,
    DiagnosticField.TASK_SUMMARY_OUTPUT_LINES,
    DiagnosticField.TASK_SUMMARY_OUTPUT_CHARS,
    DiagnosticField.STALE_IMAGES_DROPPED,
    DiagnosticField.BUFFERED_URGENT_COUNT,
    DiagnosticField.POLL_INTERVAL_SEC,
    DiagnosticField.BACKOFF_POLL_SEC,
    DiagnosticField.MIN_INFERENCE_INTERVAL_SEC,
    DiagnosticField.BUFFERED_TEXT_COUNT,
    DiagnosticField.BUFFERED_IMAGE_COUNT,
    DiagnosticField.TOOL_IMAGE_ATTACHED_COUNT,
    DiagnosticField.RECONNECT_ATTEMPT_NUM,
    DiagnosticField.SUCCESSFUL_TICKS,
    DiagnosticField.LOCKED_PROJECTION_HITS,
    DiagnosticField.NEWLY_LOCKED_PROJECTIONS,
    DiagnosticField.BUDGET_OMITTED_COUNT,
    DiagnosticField.HANGUP_DISMISS_MS,
    DiagnosticField.HANGUP_BACKGROUND_PERSIST_MS,
    DiagnosticField.HTTP_STATUS,
    -> (value as? DiagnosticValue.NumberValue)?.value?.takeIf { it >= 0 }?.let(::JsonPrimitive)
    DiagnosticField.ERROR_CATEGORY -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { code ->
            if (taskSummaryFailed) TaskSummaryError.entries.any { it.code == code }
            else code in setOf("connection", "remote_tool", "timeout")
        }?.let(::JsonPrimitive)
    DiagnosticField.NETWORK_WAIT_MS -> (value as? DiagnosticValue.NumberValue)?.value
        ?.takeIf { it >= 0 }?.let(::JsonPrimitive)
    DiagnosticField.RETRY_ATTEMPT -> (value as? DiagnosticValue.NumberValue)?.value
        ?.takeIf { it in 0L..2L }?.let(::JsonPrimitive)
    DiagnosticField.TASK_SUMMARY_COMPRESSED,
    DiagnosticField.TASK_SUMMARY_RECOMPRESSED,
    DiagnosticField.REPLY_DELIVERED_TO_CHAT,
    DiagnosticField.CACHE_PREFIX_SHARED,
    DiagnosticField.URGENT_TRIGGERED,
    DiagnosticField.SILENT_PAUSE,
    DiagnosticField.SCREEN_INTERACTIVE,
    DiagnosticField.WAKELOCK_ACQUIRED,
    DiagnosticField.WARM_WAIT_TIMED_OUT,
    DiagnosticField.TARGET_FALLBACK,
    DiagnosticField.HANDSHAKE_RETRY_ATTEMPTED,
    DiagnosticField.HANDSHAKE_RETRY_SUCCEEDED,
    DiagnosticField.VOICE_REPLY_TRANSCRIPT_STRIPPED,
    DiagnosticField.INLINE_TRANSLATION_ATTACHED,
    DiagnosticField.HAS_MATERIAL,
    DiagnosticField.META_PRESENT,
    -> (value as? DiagnosticValue.BooleanValue)?.value?.let(::JsonPrimitive)
    DiagnosticField.TRACE_ID -> (value as? DiagnosticValue.NumberValue)?.value
        ?.takeIf { it > 0 }?.let(::JsonPrimitive)
    DiagnosticField.PROVIDER_CODE -> (value as? DiagnosticValue.NumberValue)?.value
        ?.takeIf { it in 0L..99999L }?.let(::JsonPrimitive)
    DiagnosticField.PACKET_STATUS -> (value as? DiagnosticValue.NumberValue)?.value
        ?.takeIf { it in 0L..255L }?.let(::JsonPrimitive)

    DiagnosticField.SPEECH_OUTCOME,
    DiagnosticField.RESPONSE_FORMAT,
    DiagnosticField.TAG,
    DiagnosticField.STAGE,
    DiagnosticField.STATE,
    DiagnosticField.RESULT,
    DiagnosticField.REASON,
    DiagnosticField.SOURCE,
    DiagnosticField.STATUS,
    DiagnosticField.PROVIDER,
    DiagnosticField.PROVIDER_STATUS,
    DiagnosticField.GOOGLE_ERROR_REASON,
    DiagnosticField.GOOGLE_ERROR_DOMAIN,
    DiagnosticField.STREAM_END,
    DiagnosticField.FAILURE_STAGE,
    DiagnosticField.TOOL_EXPOSURE_MODE,
    DiagnosticField.TOOL_PROXY_ACTION,
    DiagnosticField.TOOL_SOURCE,
    DiagnosticField.VOICE_ERROR,
    -> (value as? DiagnosticValue.EnumValue)?.value
        ?.takeIf { isSafeEnum(field, it) }
        ?.let(::JsonPrimitive)

    DiagnosticField.SERVICE_READY,
    DiagnosticField.ENABLED_BY_MANAGER,
    DiagnosticField.SETTINGS_SECURE_FOUND,
    DiagnosticField.SETTINGS_SECURE_READABLE,
    -> (value as? DiagnosticValue.BooleanValue)?.value?.let(::JsonPrimitive)

    // Never pass through an unrecognized provider string, even when it looks like an enum.
    DiagnosticField.FINISH_REASON -> (value as? DiagnosticValue.EnumValue)?.value
        ?.let { JsonPrimitive(if (it in SAFE_FINISH_REASONS) it else "UNKNOWN") }

    DiagnosticField.HOST -> (value as? DiagnosticValue.HostValue)?.value
        ?.let(::sanitizeHost)?.let(::JsonPrimitive)

    DiagnosticField.PATH -> (value as? DiagnosticValue.PathValue)?.value
        ?.let(::sanitizePath)?.let(::JsonPrimitive)

    DiagnosticField.PROTOCOL_PATH -> (value as? DiagnosticValue.ProtocolPathValue)?.value
        ?.let(::sanitizeProtocolPath)?.let(::JsonPrimitive)

    DiagnosticField.UNKNOWN_SCHEMA_KEY -> (value as? DiagnosticValue.SchemaKeyValue)?.value
        ?.takeIf(UNKNOWN_SCHEMA_KEY_PATTERN::matches)?.let(::JsonPrimitive)

    DiagnosticField.METHOD -> (value as? DiagnosticValue.EnumValue)?.value?.uppercase()
        ?.takeIf { it in HTTP_METHODS }?.let(::JsonPrimitive)

    DiagnosticField.SPEED -> (value as? DiagnosticValue.EnumValue)?.value?.toFloatOrNull()
        ?.takeIf { it in 0.75f..1.35f }?.let(::JsonPrimitive)
    DiagnosticField.LINE -> (value as? DiagnosticValue.NumberValue)?.value
        ?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.let(::JsonPrimitive)
    DiagnosticField.STATUS_CODE -> (value as? DiagnosticValue.NumberValue)?.value
        ?.takeIf { it in 100L..599L }?.let(::JsonPrimitive)

    DiagnosticField.DURATION_MS,
    DiagnosticField.AUTH_MS,
    DiagnosticField.PAYLOAD_BUILD_MS,
    DiagnosticField.SERIALIZE_MS,
    DiagnosticField.DISPATCH_QUEUE_MS,
    DiagnosticField.DNS_MS,
    DiagnosticField.CONNECT_MS,
    DiagnosticField.TLS_MS,
    DiagnosticField.BEFORE_REQUEST_HEADERS_MS,
    DiagnosticField.REQUEST_BODY_WRITE_MS,
    DiagnosticField.CLIENT_REQUEST_BODY_END_MS,
    DiagnosticField.RESPONSE_HEADERS_WAIT_MS,
    DiagnosticField.REQUEST_START_MS,
    DiagnosticField.RESPONSE_HEADERS_MS,
    DiagnosticField.FIRST_CHUNK_MS,
    DiagnosticField.FIRST_EMITTED_TEXT_MS,
    DiagnosticField.AFTER_FIRST_TOKEN_MS,
    DiagnosticField.AUDIO_PREPARE_MS,
    DiagnosticField.AUDIO_HISTORY_HITS,
    DiagnosticField.AUDIO_HISTORY_MISSES,
    DiagnosticField.DIRECT_AUDIO_COUNT,
    DiagnosticField.AUDIO_BYTES,
    DiagnosticField.COUNT,
    DiagnosticField.SIZE_BYTES,
    DiagnosticField.MESSAGE_LENGTH,
    DiagnosticField.SYSTEM_PROMPT_BYTES,
    DiagnosticField.HISTORY_TEXT_BYTES,
    DiagnosticField.IMAGE_BYTES,
    DiagnosticField.TOOL_DEFINITION_BYTES,
    DiagnosticField.TOOL_RESULT_BYTES,
    DiagnosticField.TURN,
    DiagnosticField.TOOL_CONTINUATION_INDEX,
    DiagnosticField.STEP_ID,
    DiagnosticField.WIRE_EVENTS,
    DiagnosticField.RESPONSE_FRAMES,
    DiagnosticField.MALFORMED_FRAMES,
    DiagnosticField.CANDIDATE_COUNT,
    DiagnosticField.EMPTY_CANDIDATE_FRAMES,
    DiagnosticField.USAGE_ONLY_FRAMES,
    DiagnosticField.RAW_PARTS,
    DiagnosticField.RAW_TEXT_PARTS,
    DiagnosticField.RAW_THOUGHT_PARTS,
    DiagnosticField.RAW_TOOL_CALLS,
    DiagnosticField.MALFORMED_TOOL_CALLS,
    DiagnosticField.PARSED_CHUNKS,
    DiagnosticField.IGNORED_FRAMES,
    DiagnosticField.PARSED_TOOL_CALLS,
    DiagnosticField.OUTPUT_PARTS,
    DiagnosticField.ESTIMATED_TOKENS,
    DiagnosticField.TRIGGER_TOKENS,
    -> (value as? DiagnosticValue.NumberValue)?.value?.takeIf { it >= 0 }?.let(::JsonPrimitive)

    DiagnosticField.VIOLATION_COUNT,
    DiagnosticField.TOOL_COUNT,
    DiagnosticField.MCP_TOOL_COUNT,
    -> (value as? DiagnosticValue.NumberValue)?.value
        ?.takeIf { it in 0..MAX_STRUCTURED_DIAGNOSTIC_COUNT }
        ?.let(::JsonPrimitive)

    DiagnosticField.FIRST_TOKEN_MS -> (value as? DiagnosticValue.NumberValue)?.value
        ?.takeIf { it in 0..MAX_FIRST_TOKEN_MILLIS }
        ?.let(::JsonPrimitive)

    DiagnosticField.INPUT_TOKENS, DiagnosticField.CACHED_TOKENS, DiagnosticField.OUTPUT_TOKENS -> when (value) {
        is DiagnosticValue.NumberValue -> value.value.takeIf { it >= 0 }?.let(::JsonPrimitive)
        DiagnosticValue.NotReported -> JsonPrimitive("未上报")
        else -> null
    }

    DiagnosticField.CONVERSATION_TAG -> (value as? DiagnosticValue.ConversationTagValue)?.value
        ?.takeIf(CONVERSATION_TAG_PATTERN::matches)?.let(::JsonPrimitive)

    DiagnosticField.MODEL_ID -> (value as? DiagnosticValue.ModelIdValue)?.value
        ?.takeIf(::isSafeModelId)?.let(::JsonPrimitive)

    DiagnosticField.TOOL_NAME -> (value as? DiagnosticValue.ToolNameValue)?.value
        ?.takeIf(::isSafeToolName)?.let(::JsonPrimitive)

    DiagnosticField.EXCEPTION_TYPES -> (value as? DiagnosticValue.ExceptionTypesValue)?.values
        ?.takeIf { it.isNotEmpty() && it.size <= MAX_EXCEPTION_TYPES }
        ?.takeIf { values -> values.all(::isSafeExceptionType) }
        ?.joinToString(" -> ")
        ?.let(::JsonPrimitive)
}

internal fun sanitizeProtocolPath(value: String): String? {
    if (value.length !in 1..MAX_PROTOCOL_PATH_LENGTH) return null
    val segments = value.split('.')
    if (segments.any { it.lowercase() !in SAFE_PROTOCOL_PATH_SEGMENTS }) return null
    return segments.joinToString(".") { it.lowercase() }
}

internal fun extractSafeLogFields(message: String): Map<DiagnosticField, DiagnosticValue> = buildMap {
    SAFE_LOG_FIELD_PATTERN.findAll(message).forEach { match ->
        val rawKey = match.groupValues[1].lowercase()
        val rawValue = match.groupValues[2].trimEnd(',', ';', ')', ']', '}')
        val (field, value) = when (rawKey) {
            "stage" -> DiagnosticField.STAGE to DiagnosticValue.EnumValue(rawValue)
            "state" -> DiagnosticField.STATE to DiagnosticValue.EnumValue(rawValue)
            "result" -> DiagnosticField.RESULT to DiagnosticValue.EnumValue(rawValue)
            "reason" -> DiagnosticField.REASON to DiagnosticValue.EnumValue(rawValue)
            "source" -> DiagnosticField.SOURCE to DiagnosticValue.EnumValue(rawValue)
            "status" -> {
                val statusCode = rawValue.uppercase().removePrefix("HTTP").toIntOrNull()
                if (statusCode != null) DiagnosticField.STATUS_CODE to DiagnosticValue.NumberValue(statusCode.toLong())
                else DiagnosticField.STATUS to DiagnosticValue.EnumValue(rawValue)
            }
            "http", "httpstatus", "http_status", "httpcode", "http_code", "statuscode", "status_code", "responsecode" ->
                DiagnosticField.STATUS_CODE to DiagnosticValue.NumberValue(rawValue.uppercase().removePrefix("HTTP").toLongOrNull() ?: -1L)
            "duration", "durationms", "duration_ms", "elapsed", "elapsedms", "elapsed_ms", "timeoutms", "timeout_ms" ->
                DiagnosticField.DURATION_MS to DiagnosticValue.NumberValue(rawValue.removeSuffix("ms").toLongOrNull() ?: -1L)
            "bytes", "size", "sizebytes", "size_bytes" ->
                DiagnosticField.SIZE_BYTES to DiagnosticValue.NumberValue(rawValue.toLongOrNull() ?: -1L)
            "count", "nodes", "variants", "visible", "steps", "chars", "characters",
            "storedcompressed", "activecompressed", "danglingcompressed", "summarychars",
            "voicetools", "voicetoolexecuted", "voicetoolpending", "voicedrafts", "voicereplies",
            "voicesegments", "voiceaudiosegments", "voiceemptyaudiosegments" ->
                DiagnosticField.COUNT to DiagnosticValue.NumberValue(rawValue.toLongOrNull() ?: -1L)
            "model", "modelid", "model_id" -> DiagnosticField.MODEL_ID to DiagnosticValue.ModelIdValue(rawValue)
            "tool", "toolname", "tool_name" -> DiagnosticField.TOOL_NAME to DiagnosticValue.ToolNameValue(rawValue)
            "host" -> DiagnosticField.HOST to DiagnosticValue.HostValue(rawValue)
            "path" -> DiagnosticField.PATH to DiagnosticValue.PathValue(rawValue)
            "method" -> DiagnosticField.METHOD to DiagnosticValue.EnumValue(rawValue)
            "exception", "exceptiontype", "exception_type", "errortype", "error_type" ->
                DiagnosticField.EXCEPTION_TYPES to DiagnosticValue.ExceptionTypesValue(rawValue.split("->").map(String::trim))
            else -> return@forEach
        }
        if (!isKnownTextLogEnum(field, rawValue)) return@forEach
        put(field, value)
    }
}

private fun isKnownTextLogEnum(field: DiagnosticField, value: String): Boolean {
    val normalized = value.lowercase()
    return when (field) {
        DiagnosticField.STAGE -> normalized in SAFE_TEXT_LOG_STAGES
        DiagnosticField.STATE,
        DiagnosticField.RESULT,
        DiagnosticField.STATUS,
        -> normalized in SAFE_TEXT_LOG_STATES
        DiagnosticField.REASON -> normalized in SAFE_TEXT_LOG_REASONS
        DiagnosticField.SOURCE -> normalized in SAFE_TEXT_LOG_SOURCES
        DiagnosticField.EXCEPTION_TYPES -> value.split("->").all { type ->
            SAFE_EXCEPTION_SUFFIX_PATTERN.containsMatchIn(type.trim())
        }
        else -> true
    }
}

private fun sanitizeHost(value: String): String? {
    if (value.length !in 1..253) return null
    val host = value.lowercase().trimEnd('.')
    if (host.length !in 1..253 || !HOST_PATTERN.matches(host)) return null
    if (host.split('.').any { it.length !in 1..63 || it.startsWith('-') || it.endsWith('-') }) return null
    if (SECRET_HOST_PATTERN.containsMatchIn(host)) return "[redacted-host]"
    return host
}

private fun sanitizePath(value: String): String? {
    if (value.length > MAX_INPUT_PATH_LENGTH) return null
    val path = value.substringBefore('?').substringBefore('#')
    if (!path.startsWith('/') || path.length > MAX_PATH_LENGTH) return null
    if (path.any { it !in PATH_CHARACTERS }) return null

    var previousSegment: String? = null
    val sanitizedSegments = path.split('/').mapIndexed { index, segment ->
        if (index == 0 || segment.isEmpty()) return@mapIndexed segment
        val routeSegment = segment.substringBefore(':')
        val actionSegment = segment.substringAfter(':', missingDelimiterValue = "")
        val lower = routeSegment.lowercase()
        val safeSegment = when {
            lower in SAFE_PATH_SEGMENTS -> routeSegment
            previousSegment == "models" || previousSegment == "model" ->
                routeSegment.takeIf(::isSafeModelId) ?: "[redacted]"
            else -> "[redacted]"
        }
        previousSegment = lower.takeIf { it in SAFE_PATH_SEGMENTS }
        if (':' !in segment) {
            safeSegment
        } else {
            val safeAction = actionSegment.takeIf { it.lowercase() in SAFE_PATH_ACTIONS }
            "$safeSegment:${safeAction ?: "[redacted]"}"
        }
    }
    return sanitizedSegments.joinToString("/")
}

private fun isSafeEnum(field: DiagnosticField, value: String): Boolean {
    if (value.length !in 1..MAX_ENUM_LENGTH || !SAFE_ENUM_PATTERN.matches(value)) return false
    return when (field) {
        DiagnosticField.STREAM_END -> value == "closed" || value == "failed"
        DiagnosticField.SPEECH_OUTCOME -> value in SAFE_SPEECH_OUTCOMES
        DiagnosticField.RESPONSE_FORMAT -> value in SAFE_SPEECH_FORMATS
        DiagnosticField.FAILURE_STAGE -> value in SAFE_FAILURE_STAGES || value in TOOL_FAILURE_STAGES
        DiagnosticField.TOOL_EXPOSURE_MODE -> value in SAFE_TOOL_EXPOSURE_MODES
        DiagnosticField.TOOL_PROXY_ACTION -> value in SAFE_TOOL_PROXY_ACTIONS
        DiagnosticField.TOOL_SOURCE -> value in SAFE_TOOL_SOURCES
        DiagnosticField.VOICE_ERROR -> value in SAFE_VOICE_ERRORS
        DiagnosticField.TAG -> value in SAFE_TEXT_LOG_TAGS
        DiagnosticField.STAGE -> value in SAFE_ENUM_STAGES
        DiagnosticField.RESULT -> value == "empty_output" || value.lowercase() in SAFE_TEXT_LOG_STATES
        DiagnosticField.STATE,
        DiagnosticField.STATUS,
        -> value.lowercase() in SAFE_TEXT_LOG_STATES
        DiagnosticField.REASON -> value.lowercase() in SAFE_ENUM_REASONS
        DiagnosticField.SOURCE -> value.lowercase() in SAFE_ENUM_SOURCES
        DiagnosticField.PROVIDER -> value.lowercase() in SAFE_ENUM_PROVIDERS
        DiagnosticField.PROVIDER_STATUS -> value in SAFE_PROVIDER_STATUSES
        DiagnosticField.GOOGLE_ERROR_REASON -> value in SAFE_GOOGLE_ERROR_REASONS
        DiagnosticField.GOOGLE_ERROR_DOMAIN -> value in SAFE_GOOGLE_ERROR_DOMAINS
        else -> false
    }
}

private fun isSafeModelId(value: String): Boolean = value.length in 1..MAX_MODEL_ID_LENGTH &&
    MODEL_ID_PATTERN.matches(value) &&
    !SECRET_TEXT_PATTERN.containsMatchIn(value)

private fun isSafeToolName(value: String): Boolean = value.length in 1..MAX_TOOL_NAME_LENGTH &&
    TOOL_NAME_PATTERN.matches(value) &&
    !SECRET_TEXT_PATTERN.containsMatchIn(value)

private fun isSafeExceptionType(value: String): Boolean = value.length in 1..MAX_EXCEPTION_TYPE_LENGTH &&
    EXCEPTION_TYPE_PATTERN.matches(value)

private fun Throwable.exceptionTypeChain(): List<String> = buildList {
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = this@exceptionTypeChain
    while (current != null && seen.add(current) && size < MAX_EXCEPTION_TYPES) {
        add(current::class.java.simpleName.ifBlank { "Throwable" })
        current = current.cause
    }
}

internal class DiagnosticLogWriter(
    val directory: File,
    private val maxBytesPerFile: Long = DIAGNOSTIC_FILE_MAX_BYTES,
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DiagnosticLogWriter").apply { isDaemon = true }
    }

    @Volatile
    private var closed = false

    private var nextSequence: Long? = null
    private var activeFileIndex: Int? = null

    fun append(record: DiagnosticRecord) {
        if (closed) return
        runCatching {
            executor.execute {
                runCatching { appendOnWriter(record) }
            }
        }
    }

    fun flushSync() {
        if (closed) return
        runOnWriter {
            ensureStorageState()
            ringFiles().forEach { file ->
                if (file.exists()) RandomAccessFile(file, "rw").use { it.fd.sync() }
            }
        }
    }

    fun readEventsJsonl(): String {
        if (closed) return ""
        return runOnWriter {
            ensureStorageState()
            ringFiles().asSequence()
                .filter(File::isFile)
                .flatMap { file -> file.readLines(Charsets.UTF_8).asSequence() }
                .mapNotNull(::sequenceAndLine)
                .sortedBy { it.first }
                .joinToString(separator = "\n", postfix = "\n") { it.second }
        }
    }

    fun close() {
        if (closed) return
        flushSync()
        closed = true
        executor.shutdown()
        runCatching { executor.awaitTermination(1, TimeUnit.SECONDS) }
    }

    private fun appendOnWriter(record: DiagnosticRecord) {
        ensureStorageState()
        val sequence = checkNotNull(nextSequence)
        val line = encodeRecord(record.copy(sequence = sequence))
        if (line.size > maxBytesPerFile) return

        val files = ringFiles()
        var active = checkNotNull(activeFileIndex)
        var target = files[active]
        if (target.length() + line.size > maxBytesPerFile) {
            active = 1 - active
            target = files[active]
            target.parentFile?.mkdirs()
            target.writeBytes(ByteArray(0))
            activeFileIndex = active
        }
        target.parentFile?.mkdirs()
        FileOutputStream(target, true).use { it.write(line) }
        nextSequence = sequence + 1
    }

    private fun ensureStorageState() {
        if (nextSequence != null && activeFileIndex != null) return
        directory.mkdirs()
        ringFiles().filter { it.isFile && it.length() > maxBytesPerFile }.forEach { it.writeBytes(ByteArray(0)) }
        val recent = ringFiles().mapNotNull { file ->
            if (!file.isFile) return@mapNotNull null
            file.readLines(Charsets.UTF_8).mapNotNull(::sequenceAndLine).maxByOrNull { it.first }
        }
        nextSequence = (recent.maxOfOrNull { it.first } ?: 0L) + 1L
        activeFileIndex = ringFiles().indices.maxByOrNull { index ->
            ringFiles()[index].takeIf(File::isFile)?.let { file ->
                file.readLines(Charsets.UTF_8).mapNotNull(::sequenceAndLine).maxOfOrNull { it.first }
            } ?: 0L
        } ?: 0
    }

    private fun ringFiles(): List<File> = listOf(
        File(directory, "events-0.jsonl"),
        File(directory, "events-1.jsonl"),
    )

    private fun <T> runOnWriter(block: () -> T): T {
        val task: Future<T> = executor.submit<T> { block() }
        return task.get()
    }

    private fun sequenceAndLine(line: String): Pair<Long, String>? = runCatching {
        val json = Json.parseToJsonElement(line) as? JsonObject ?: return@runCatching null
        val sequence = json["sequence"]?.let { (it as? JsonPrimitive)?.content?.toLongOrNull() }
            ?: return@runCatching null
        if (json["event"]?.let { (it as? JsonPrimitive)?.content } == "text_log") {
            val fields = json["fields"] as? JsonObject ?: return@runCatching null
            if (fields.keys.none { it !in EMPTY_TEXT_LOG_FIELD_NAMES }) return@runCatching null
        }
        if (json["event"]?.let { (it as? JsonPrimitive)?.content } == "generation_stage") {
            val fields = json["fields"] as? JsonObject ?: return@runCatching null
            val stage = fields["stage"]?.let { (it as? JsonPrimitive)?.content }
            if (stage !in EXPORTED_GENERATION_STAGES) return@runCatching null
        }
        if (json["event"]?.let { (it as? JsonPrimitive)?.content } == "http_request") {
            val fields = json["fields"] as? JsonObject ?: return@runCatching null
            val host = fields["host"]?.let { (it as? JsonPrimitive)?.content }
            val path = fields["path"]?.let { (it as? JsonPrimitive)?.content }
            if ((host != null && isFaviconHost(host)) || (path != null && isFaviconPath(path))) {
                return@runCatching null
            }
        }
        sequence to line
    }.getOrNull()

    private fun encodeRecord(record: DiagnosticRecord): ByteArray {
        val json = buildJsonObject {
            put("sequence", JsonPrimitive(record.sequence))
            put("timestamp_ms", JsonPrimitive(record.timestampMillis))
            put("event", JsonPrimitive(record.kind.name.lowercase()))
            put("fields", buildJsonObject {
                record.fields.toSortedMap(compareBy { it.name }).forEach { (field, value) ->
                    put(field.name.lowercase(), value)
                }
            })
        }
        return (json.toString() + "\n").encodeToByteArray()
    }

}

private val EMPTY_TEXT_LOG_FIELD_NAMES = setOf("tag", "message_length")
private val EXPORTED_GENERATION_STAGES = setOf(
    "generation_summary", "tool_execution", "voice_materialization", "model_request_prepared", "provider_first_chunk_consumed",
    "provider_text_consumed", "provider_stream_collected", "final_text_event_emitted",
    "tts_first_audio", "asr_final",
)

private const val DIAGNOSTIC_FILE_MAX_BYTES = 1024L * 1024L
private const val MAX_ENUM_LENGTH = 64
private const val MAX_MODEL_ID_LENGTH = 128
private const val MAX_TOOL_NAME_LENGTH = 96
private const val MAX_EXCEPTION_TYPE_LENGTH = 128
private const val MAX_EXCEPTION_TYPES = 8
private const val MAX_PATH_LENGTH = 512
private const val MAX_INPUT_PATH_LENGTH = 4096
private const val MAX_TEXT_SCAN_LENGTH = 4096
private const val MAX_PROTOCOL_PATH_LENGTH = 192
private const val MAX_STRUCTURED_DIAGNOSTIC_COUNT = 10_000L
private const val MAX_FIRST_TOKEN_MILLIS = 86_400_000L
private val UNKNOWN_SCHEMA_KEY_PATTERN = Regex("[A-Za-z0-9_${'$'}]{1,32}")
private val SAFE_ENUM_PATTERN = Regex("[A-Za-z][A-Za-z0-9_.:-]{0,63}")
private val PLAYBACK_SPEED = Regex("""(?:^|\s)speed=([01](?:\.\d{1,8})?)(?=\s|$|,)""")
private val SCRIPT_LINE = Regex("""(?:^|\s)line=(\d+)(?=\s|$)""")
private val SAFE_LOG_FIELD_PATTERN = Regex("(?i)([a-z][a-z0-9_]*)=([A-Za-z0-9_.:+/-]{1,128})")
private val HOST_PATTERN = Regex("[A-Za-z0-9.-]+")
private val MODEL_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_.:+-]{0,127}")
private val TOOL_NAME_PATTERN = Regex("[A-Za-z][A-Za-z0-9_.:-]{0,95}")
private val EXCEPTION_TYPE_PATTERN = Regex("[A-Za-z_$][A-Za-z0-9_$]{0,127}")
private val SAFE_EXCEPTION_SUFFIX_PATTERN = Regex("(?:Exception|Error|Throwable)$")
private val SECRET_TEXT_PATTERN = Regex("(?i)(?:sk-[A-Za-z0-9_-]{12,}|bearer|api[_-]?key|token=|secret=)")
private val SECRET_HOST_PATTERN = Regex("(?i)(?:^|\\.)(?:sk-[a-z0-9_-]{12,}|[a-z0-9_-]{48,})(?:\\.|$)")
private val PATH_CHARACTERS = "/abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._:-"
private val HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
private val SAFE_PATH_SEGMENTS = setOf(
    "v1", "v2", "v3", "v1beta", "v1internal", "api", "openai", "anthropic", "google",
    "chat", "completions", "responses", "messages", "models", "model", "generatecontent",
    "streamgeneratecontent", "counttokens", "embeddings", "audio", "speech", "transcriptions",
    "translations", "images", "generations", "edits", "moderations", "files", "uploads",
    "search", "rerank", "usage", "quota", "tokens", "oauth", "callback", "webhook",
)
private val SAFE_PATH_ACTIONS = setOf(
    "generatecontent", "streamgeneratecontent", "counttokens", "fetchavailablemodels",
    "generateimage", "embedcontent", "batchembedcontents",
)
private val SAFE_PROTOCOL_PATH_SEGMENTS = setOf(
    "contents", "parts", "role", "function_call", "function_response", "thought_signature",
    "system_instruction", "generation_config",
    "request", "tools", "function_declarations", "parameters", "properties", "required",
    "type", "format", "enum", "items", "any_of", "one_of", "nullable", "description",
    "min_items", "max_items", "min_length", "max_length", "minimum", "maximum", "*",
)
private val SAFE_PROVIDER_STATUSES = setOf(
    "INVALID_ARGUMENT", "FAILED_PRECONDITION", "PERMISSION_DENIED", "UNAUTHENTICATED",
    "RESOURCE_EXHAUSTED", "NOT_FOUND", "ALREADY_EXISTS", "ABORTED", "OUT_OF_RANGE",
    "UNAVAILABLE", "DATA_LOSS", "INTERNAL", "UNKNOWN", "CANCELLED", "DEADLINE_EXCEEDED",
)
// ErrorInfo values come from response bodies. Exact matches prevent arbitrary identifiers from entering the export.
private val SAFE_GOOGLE_ERROR_REASONS = setOf(
    "INVALID_THOUGHT_SIGNATURE", "INVALID_FUNCTION_RESPONSE", "INVALID_FUNCTION_CALL", "INVALID_TURN_ROLE",
    "INVALID_PARTS", "INVALID_CONTENTS", "INVALID_FUNCTION_DECLARATION", "INVALID_SYSTEM_INSTRUCTION",
    "INVALID_GENERATION_CONFIG",
    "ACCESS_TOKEN_SCOPE_INSUFFICIENT", "API_KEY_ANDROID_APP_BLOCKED", "API_KEY_HTTP_REFERRER_BLOCKED",
    "API_KEY_INVALID", "API_KEY_IP_ADDRESS_BLOCKED", "API_KEY_SERVICE_BLOCKED", "BILLING_DISABLED",
    "CONSUMER_INVALID", "LOCATION_POLICY_VIOLATED", "RATE_LIMIT_EXCEEDED", "RESOURCE_QUOTA_EXCEEDED",
    "SERVICE_DISABLED", "USER_PROJECT_DENIED",
)
private val SAFE_GOOGLE_ERROR_DOMAINS = setOf(
    "googleapis.com", "generativelanguage.googleapis.com",
    "cloudcode-pa.googleapis.com", "daily-cloudcode-pa.googleapis.com",
)
private val SAFE_ENUM_PROVIDERS = setOf(
    "google", "gemini_oauth", "claude", "openai_chat_completions", "openai_responses",
)
private val SAFE_SPEECH_OUTCOMES = setOf(
    "success", "empty_terminal", "aggregate_skipped", "provider_error", "invalid_response",
    "transport_error", "cancelled", "empty_audio", "invalid_hex", "invalid_status",
)
private val SAFE_SPEECH_FORMATS = setOf("sse", "json", "other", "unknown")
private val SAFE_FINISH_REASONS = setOf(
    "CONTENT_FILTER", "REFUSAL", "LENGTH", "MAX_OUTPUT_TOKENS", "INSUFFICIENT_SYSTEM_RESOURCE",
    "MODEL_CONTEXT_WINDOW_EXCEEDED", "PAUSE_TURN", "ERROR",
    "FINISH_REASON_UNSPECIFIED", "STOP", "MAX_TOKENS", "SAFETY", "RECITATION", "LANGUAGE",
    "OTHER", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "MALFORMED_FUNCTION_CALL", "IMAGE_SAFETY",
    "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION", "IMAGE_OTHER", "NO_IMAGE", "UNEXPECTED_TOOL_CALL",
    "TOO_MANY_TOOL_CALLS", "MISSING_THOUGHT_SIGNATURE", "UNKNOWN",
)
private val TOOL_CONTEXT_FIELDS = setOf(
    DiagnosticField.TOOL_EXPOSURE_MODE, DiagnosticField.TOOL_PROXY_ACTION, DiagnosticField.TOOL_SOURCE,
)
private val SAFE_TOOL_EXPOSURE_MODES = setOf("native", "compact_proxy", "on_demand")
private val SAFE_TOOL_PROXY_ACTIONS = setOf("direct", "mcp_call", "mcp_inspect")
private val SAFE_TOOL_SOURCES = setOf("built_in", "local", "search", "skill", "mcp")
private val TOOL_FAILURE_STAGES = setOf("permission", "connection", "remote_tool", "timeout")
private val SAFE_FAILURE_STAGES = setOf(
    "wire_json", "wire_envelope", "wire_shape", "wire_parse", "wire_delivery", "transport",
    "provider_error", "prompt_blocked", "empty_output", "client_processing", "request",
    "resolution", "argument_parsing", "argument_validation", "execution",
)
private val SAFE_VOICE_ERRORS = setOf(
    "NO_MODEL", "MISSING_API_KEY", "MISSING_VOICE", "MISSING_ENDPOINT", "AUTHENTICATION",
    "PERMISSION", "BALANCE", "RATE_LIMIT", "TIMEOUT", "NETWORK", "SYSTEM_ENGINE", "INVALID_REQUEST",
    "MODEL_UNAVAILABLE", "RESOURCE_NOT_FOUND", "EMPTY_AUDIO", "EMPTY_TEXT", "AUDIO_STORAGE",
    "RESPONSE_PARSING", "REQUEST_TOO_LARGE", "SERVER_ERROR", "TOOL_FAILURE", "UNKNOWN",
)
private val SAFE_TEXT_LOG_STAGES = setOf(
    "widget_js_error",
    "request_started", "request_completed", "request_failed", "provider_started", "provider_failed",
    "stream_open", "stream_closed", "response_received", "response_parsed", "generation_started",
    "generation_completed", "compression_started", "compression_completed", "compression_failed",
    "diagnostics.open", "begin", "end", "start", "complete", "completed", "failed", "error",
    "success", "waiting", "registered", "connected", "disconnected", "permission_requested",
    "permission_granted", "permission_denied", "capture_started", "capture_completed", "capture_failed",
    "ocr_started", "ocr_completed", "ocr_failed", "recognition_started", "recognition_completed",
    "recognition_failed", "user_message", "assistant_message", "armed", "rearmed", "cold_start",
    "activity", "network", "response", "tool_execution", "database", "persistence",
    "foreground_service", "startforegroundservice", "startforeground",
    "screenshot", "vision",
)
private val SAFE_ENUM_STAGES = SAFE_TEXT_LOG_STAGES + setOf(
    "task_card_updated", "task_summary_compressed", "task_summary_failed",
    "started", "auto_resumed", "watch_session_reset", "watch_expired", "tick_skipped", "tick_buffered", "tick_failed", "inference_triggered", "inference_pass",
    "inference_replied", "inference_failed", "inference_skipped_busy", "stopped",
    "reconnect_attempt", "reconnect_ok", "reconnect_failed", "tool_images",
    "generation_summary", "voice_materialization", "sentinel_tool_call", "screenshot", "vision",
    "step_started", "output_transforms_started", "text_before_transforms", "text_after_transforms",
    "text_after_visual_transforms", "visual_transforms_finished", "text_event_emitted",
    "generation_finish_transforms_started", "generation_finish_transforms_finished", "final_text_event_emitted",
    "assistant_response_started", "model_request_prepared", "provider_first_chunk_consumed",
    "first_update_callback_returned", "request_ready", "sse_done", "sse_first_event_received",
    "sse_text_received", "send_requested", "send_worker_started", "conversation_initialize_started",
    "conversation_initialize_finished", "send_state_started", "send_state_finished", "send_settings_started",
    "send_settings_finished", "user_input_preprocess_started", "user_input_preprocess_finished",
    "user_message_save_started", "user_message_save_finished", "user_message_hook_started",
    "user_message_hook_finished", "auto_compression_started", "auto_compression_finished", "send_cancelled",
    "send_failed", "completion_handler_started", "generation_flow_completed", "final_state_published",
    "generation_text_received", "text_state_published", "speech_input_finished", "conversation_save_started",
    "conversation_save_finished", "completion_handler_returning", "tts_first_audio", "audio_output_advancing",
    "speech_queue_ready", "tts_input_submitted", "raw_text_observed", "speech_input_finished_observed",
    "output_transforms_finished", "provider_text_consumed", "model_first_text", "provider_stream_collected",
)
private val SAFE_TEXT_LOG_STATES = setOf(
    "connected", "unbound", "disabled",
    "idle", "queued", "running", "sent", "pass", "skipped_pending_user", "skipped_busy",
    "skipped_no_model", "skipped_disabled", "timed_out", "cancelled", "failed", "tested",
    "active", "inactive", "waking", "observing", "observed", "not_called", "skipped",
    "unavailable", "waiting", "starting", "started", "complete", "completed", "success",
    "failure", "enabled", "disabled", "connected", "disconnected", "granted", "denied",
    "closed", "open", "ready", "missing", "present", "true", "false", "unknown",
    "not_started", "awaiting_ai", "locked", "unlocked", "aborted_repetition",
)
private val SAFE_TEXT_LOG_REASONS = setOf(
    "none", "message_sent", "model_decided_pass", "novelty_filtered", "read_only_test",
    "read_only_would_send", "user_reply_pending", "user_returned", "voice_call_active",
    "conversation_busy", "heartbeat_already_running", "minimum_interval", "no_model", "disabled",
    "timeout", "request_timeout", "service_request_timeout", "network_timeout", "network_unavailable",
    "network_transport_failure", "secure_connection_failure", "content_policy_rejected", "request_rejected",
    "authentication_failed", "payment_required", "access_denied", "resource_not_found", "request_too_large",
    "rate_limited", "server_error", "http_error", "storage_failure", "tool_execution_failure",
    "service_start_failure", "generation_failure", "cancelled", "target_changed", "state_recovered",
    "awaiting_ai", "ai_skipped", "privacy_blocked", "secure_content", "screen_app_unknown", "screen_changed",
    "cycle_limit", "ordinary_wait", "device_asleep", "device_locked", "obsolete", "accessibility_disconnected",
    "capture_failure", "capture_failed", "screen_capture_failed", "vision_failure", "vision_error", "vision_timeout",
    "tool_unavailable", "observation_skipped", "wake_failed", "permission_denied", "configuration_missing",
    "request_failed",
)
private val SAFE_TEXT_LOG_SOURCES = setOf(
    "cold_start", "user_activity", "user_message", "assistant_message", "alarm", "manual",
    "read_only_test", "in_process", "service", "chat", "normal", "voicecall", "voice_call", "camera", "screen",
    "camera_preview", "screen_capture", "ocr", "provider", "http", "heartbeat", "sentinel",
    "compression", "system", "client_privacy_policy", "unknown",
)
private val SAFE_TEXT_LOG_TAGS = setOf(
    "InteractiveWidget",
    "AIRequest", "ChatService", "CompressionDiagnostics", "FilesManager", "GenerationHandler",
    "Heartbeat", "Sentinel", "UsageLock", "VoiceCallFlow", "VoiceCallRequest", "VoiceCallText",
)
private val SAFE_ENUM_REASONS = SAFE_TEXT_LOG_REASONS + setOf(
    "access_denied", "api_error", "auth_error", "authentication_error", "bad_request",
    "billing_hard_limit_reached", "blocklist", "configuration", "content_policy_violation",
    "context_length_exceeded", "deadline_exceeded", "failed_precondition", "forbidden", "image_safety",
    "insufficient_quota", "internal_error", "invalid_api_key", "invalid_argument", "invalid_grant",
    "invalid_parameter", "invalid_request", "invalid_request_error", "missing_api_key", "missing_scrape_script",
    "missing_script", "missing_search_script", "missing_service_url", "model_armor", "model_not_found",
    "not_found", "not_found_error", "out_of_range", "overloaded_error", "payload_too_large", "payment_issue",
    "payment_required", "permission_denied", "permission_error", "prohibited_content", "quota_exceeded",
    "rate_limit_error", "rate_limit_exceeded", "rate_limited", "remote_service", "request_too_large",
    "resource_exhausted", "safety", "server_error", "spii", "too_many_requests", "unauthenticated",
    "unauthorized", "unknown_model", "unavailable", "unsupported_parameter",
)
private val SAFE_ENUM_SOURCES = SAFE_TEXT_LOG_SOURCES + setOf(
    "mcppolling",
    "normal", "voicecall", "moments", "uncaught", "claude", "google", "gemini_oauth",
    "openai_chat_completions", "openai_responses",
)

fun recordToolImages(providerType: String, count: Int) {
    if (count <= 0) return
    DiagnosticLogStore.record(DiagnosticEventKind.MCP_POLLING, mapOf(
        DiagnosticField.STAGE to DiagnosticValue.EnumValue("tool_images"),
        DiagnosticField.PROVIDER_TYPE to DiagnosticValue.EnumValue(providerType),
        DiagnosticField.TOOL_IMAGE_ATTACHED_COUNT to DiagnosticValue.NumberValue(count.toLong()),
    ))
}
