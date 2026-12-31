package me.rerere.ai.util

import me.rerere.common.http.AudioInputError
import me.rerere.common.http.audioInputError

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.ai.provider.ProviderRequestDiagnosticContext
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.common.http.RateLimitTiming
import me.rerere.common.http.parseRateLimitTimingFromHeaders
import me.rerere.common.http.parseRateLimitTimingFromJson
import me.rerere.common.http.privateFailureDiagnosticDetail
import me.rerere.common.http.safeUpstreamCode
import okhttp3.Response

class HttpException(
    message: String,
    val statusCode: Int? = null,
    cause: Throwable? = null,
    val providerCode: String? = null,
    val providerType: String? = null,
    val providerStatus: String? = null,
    val violationCount: Long? = null,
    val protocolPath: String? = null,
    val unknownSchemaKey: String? = null,
    val googleErrorReason: String? = null,
    val googleErrorDomain: String? = null,
    val retryAfterSeconds: Long? = null,
    val quotaResetAt: String? = null,
    val miniMaxError: Boolean = false,
    val audioInputError: AudioInputError? = null,
) : RuntimeException(message, cause)

class ProviderResponseParseException(
    message: String,
    cause: Throwable,
    val safeContext: String? = null,
) : RuntimeException(message, cause)

internal fun Throwable?.withHttpStatus(response: Response?): Throwable? =
    if (response != null && !response.isSuccessful) {
        val parsed = findHttpException()
        val headerTiming = parseRateLimitTimingFromHeaders(response.headers)
        val timing = RateLimitTiming(parsed?.retryAfterSeconds, parsed?.quotaResetAt).mergeWith(headerTiming)
        HttpException(
            message = this?.message ?: "HTTP ${response.code}",
            statusCode = response.code,
            cause = this,
            providerCode = parsed?.providerCode?.safeProviderIdentifier(),
            providerType = parsed?.providerType?.safeProviderIdentifier(),
            providerStatus = parsed?.providerStatus,
            violationCount = parsed?.violationCount,
            protocolPath = parsed?.protocolPath,
            unknownSchemaKey = parsed?.unknownSchemaKey,
            googleErrorReason = parsed?.googleErrorReason,
            googleErrorDomain = parsed?.googleErrorDomain,
            retryAfterSeconds = timing.retryAfterSeconds,
            quotaResetAt = timing.quotaResetAt,
            miniMaxError = parsed?.miniMaxError == true,
            audioInputError = parsed?.audioInputError,
        )
    } else this

private fun Throwable?.findHttpException(): HttpException? {
    val seen = mutableSetOf<Throwable>()
    var current = this
    while (current != null && seen.add(current)) {
        if (current is HttpException) return current
        current = current.cause
    }
    return null
}

fun JsonElement.parseErrorDetail(httpStatusCode: Int? = null, googleResponse: Boolean = false): HttpException {
    val root = this as? JsonObject
    val base = root?.get("base_resp") as? JsonObject
    val miniMaxCode = base?.get("status_code").textOrNull()?.takeIf { it.toIntOrNull()?.let { n -> n > 0 } == true }
    val errorObject = root?.get("error") as? JsonObject ?: root?.get("detail") as? JsonObject ?: root
    val code = miniMaxCode ?: errorObject?.get("code").textOrNull()?.safeProviderIdentifier()
        ?: errorObject?.get("error_code").textOrNull()?.safeProviderIdentifier()
        ?: root?.get("code").textOrNull()?.safeProviderIdentifier()
        ?: safeUpstreamCode(root?.get("error_code").textOrNull())
        ?: safeUpstreamCode(root?.get("error").textOrNull())
    val hasGoogleErrorShape = errorObject?.get("status")?.textOrNull()?.uppercase() in GOOGLE_RPC_STATUSES ||
        (errorObject?.get("details") as? JsonArray)?.any { detail ->
            (detail as? JsonObject)?.get("@type")?.textOrNull()?.startsWith("type.googleapis.com/google.rpc.") == true
        } == true
    val googleHttpStatus = errorObject?.get("code")?.textOrNull()?.toIntOrNull()
        ?.takeIf { (googleResponse || hasGoogleErrorShape) && it in 100..599 }
    val statusCode = httpStatusCode?.takeIf { it in 100..599 } ?: googleHttpStatus
    val badRequest = if (statusCode == 400) errorObject?.googleBadRequestDetails() else null
    val structure = if (statusCode == 400 && (googleResponse || hasGoogleErrorShape)) {
        errorObject?.get("message").textOrNull()?.let(::googleStructureError)
    } else null
    val errorInfo = (errorObject?.get("details") as? JsonArray)
        ?.filterIsInstance<JsonObject>()
        ?.firstOrNull { it["@type"]?.textOrNull() == "type.googleapis.com/google.rpc.ErrorInfo" }
    val timing = parseRateLimitTimingFromJson(this as? JsonObject)
    return HttpException(
        message = "Provider reported an error",
        statusCode = statusCode,
        providerCode = code,
        miniMaxError = miniMaxCode != null,
        audioInputError = root?.audioInputError(),
        providerType = errorObject?.get("type").textOrNull()?.safeProviderIdentifier()
            ?: errorObject?.get("error_type").textOrNull()?.safeProviderIdentifier(),
        providerStatus = errorObject?.get("status")?.textOrNull()
            ?.safeProviderIdentifier()?.uppercase(),
        violationCount = badRequest?.violationCount,
        protocolPath = badRequest?.protocolPath ?: structure?.path,
        unknownSchemaKey = badRequest?.unknownSchemaKey,
        googleErrorReason = structure?.reason ?: errorInfo?.get("reason")?.textOrNull(),
        googleErrorDomain = errorInfo?.get("domain")?.textOrNull(),
        retryAfterSeconds = timing.retryAfterSeconds,
        quotaResetAt = timing.quotaResetAt,
    )
}

// Some compatible endpoints return a structured rejection with HTTP 200, including
// during an SSE handshake. Leave ordinary response payloads and null error fields alone.
internal fun JsonObject.reportedProviderError(): HttpException? {
    val status = (get("base_resp") as? JsonObject)?.get("status_code").textOrNull()?.toIntOrNull()
    val error = get("error")
    val explicit = error is JsonObject || error.textOrNull()?.let { it.isNotBlank() && it != "false" && it != "0" } == true
    val code = safeUpstreamCode(get("code").textOrNull() ?: get("error_code").textOrNull())
    val detail = get("detail") as? JsonObject
    val detailError = detail != null && !containsKey("choices") && !containsKey("candidates") &&
        !containsKey("output") && !containsKey("content") &&
        listOf("status", "code", "type", "error_code", "error_type").any { key ->
            val id = safeUpstreamCode(detail[key].textOrNull())
            id != null && id != "200" && (key != "status" || id.toLongOrNull() == null)
        }
    return if (explicit || detailError || (status != null && status != 0) || get("type").textOrNull() == "error" ||
        (code != null && code != "200" && ("message" in this || "error_code" in this))
    ) parseErrorDetail() else null
}

internal fun Response.streamProviderError(cause: Throwable?): HttpException? {
    if (!isSuccessful) return toHttpException(cause)
    if (cause !is IllegalStateException || !cause.message.orEmpty().startsWith("Invalid content-type:")) return null
    return runCatching {
        val body = Json.parseToJsonElement(peekBody(MAX_PROVIDER_ERROR_BODY_BYTES).string()) as? JsonObject
        body?.reportedProviderError()
    }.getOrNull()
}

fun Response.toHttpException(
    cause: Throwable? = null,
    readFromPeekBody: Boolean = false,
    googleResponse: Boolean = false,
): HttpException {
    val parsed = runCatching {
        if (readFromPeekBody) peekBody(MAX_PROVIDER_ERROR_BODY_BYTES).string() else body?.string().orEmpty()
    }
        .mapCatching { body ->
            if (body.isBlank()) {
                HttpException("HTTP $code ${message.ifBlank { "request failed" }}")
            } else {
                Json.parseToJsonElement(body).parseErrorDetail(code, googleResponse)
            }
        }
        .getOrElse { error ->
            HttpException(
                "HTTP $code ${message.ifBlank { "request failed" }}",
                cause = ProviderResponseParseException(
                    "Provider error response could not be parsed",
                    error,
                ),
            )
        }
    val headerTiming = parseRateLimitTimingFromHeaders(headers)
    val timing = RateLimitTiming(parsed.retryAfterSeconds, parsed.quotaResetAt).mergeWith(headerTiming)
    return HttpException(
        message = parsed.message ?: "HTTP $code ${message.ifBlank { "request failed" }}",
        statusCode = code,
        cause = parsed.cause ?: cause,
        providerCode = parsed.providerCode,
        providerType = parsed.providerType,
        providerStatus = parsed.providerStatus,
        violationCount = parsed.violationCount,
        protocolPath = parsed.protocolPath,
        unknownSchemaKey = parsed.unknownSchemaKey,
        googleErrorReason = parsed.googleErrorReason,
        googleErrorDomain = parsed.googleErrorDomain,
        retryAfterSeconds = timing.retryAfterSeconds,
        quotaResetAt = timing.quotaResetAt,
        miniMaxError = parsed.miniMaxError,
        audioInputError = parsed.audioInputError,
    ).also { wrapped ->
        if (parsed.cause != null && cause != null && parsed.cause !== cause) {
            wrapped.addSuppressed(cause)
        }
    }
}

private fun JsonElement?.textOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull

private val providerIdentifierPattern = Regex("[A-Za-z0-9_.-]{1,64}")
private val GOOGLE_RPC_STATUSES = setOf(
    "CANCELLED", "UNKNOWN", "INVALID_ARGUMENT", "DEADLINE_EXCEEDED", "NOT_FOUND", "ALREADY_EXISTS",
    "PERMISSION_DENIED", "RESOURCE_EXHAUSTED", "FAILED_PRECONDITION", "ABORTED", "OUT_OF_RANGE",
    "UNAUTHENTICATED", "INTERNAL", "UNAVAILABLE", "DATA_LOSS", "UNIMPLEMENTED",
)
private val knownSafeProviderIdentifiers = setOf(
    "access_denied", "api_error", "auth_error", "authentication_error", "bad_request", "billing_hard_limit_reached",
    "blocklist", "configuration", "content_policy_violation", "context_length_exceeded", "deadline_exceeded",
    "failed_precondition", "forbidden", "image_safety", "insufficient_quota", "internal_error", "invalid_api_key",
    "invalid_argument", "invalid_grant", "invalid_parameter", "invalid_request", "invalid_request_error",
    "missing_api_key", "missing_scrape_script", "missing_script", "missing_search_script", "missing_service_url",
    "model_armor", "model_not_found", "not_found", "not_found_error", "out_of_range", "overloaded_error",
    "payload_too_large", "payment_issue", "payment_required", "permission_denied", "permission_error",
    "prohibited_content", "quota_exceeded", "rate_limit_error", "rate_limit_exceeded", "rate_limited",
    "remote_service", "request_too_large", "resource_exhausted", "safety", "server_error", "spii",
    "too_many_requests", "unauthenticated", "unauthorized", "unknown_model", "unavailable",
    "unsupported_parameter",
)
private val safeResponseContextPattern = Regex("content_type=(?:missing|[A-Za-z0-9!#$&^_.+-]{1,64}/[A-Za-z0-9!#$&^_.+-]{1,64})")

internal fun String.safeProviderIdentifier(): String? {
    val normalized = lowercase()
    return normalized.takeIf {
        providerIdentifierPattern.matches(this) &&
            (it in knownSafeProviderIdentifiers || safeUpstreamCode(it) != null || it.matches(Regex("[0-9]{1,10}")))
    }
}

fun Throwable.safeFailureDiagnostic(): String {
    val seen = mutableSetOf<Throwable>()
    val details = buildList {
        var current: Throwable? = this@safeFailureDiagnostic
        while (current != null && seen.add(current) && size < 8) {
            val detail = when (current) {
                is HttpException -> listOfNotNull(
                    current.statusCode?.let { "http=$it" },
                    current.providerCode?.safeProviderIdentifier()?.let { "provider_code=$it" },
                    current.providerType?.safeProviderIdentifier()?.let { "provider_type=$it" },
                    current.providerStatus?.safeProviderIdentifier()?.uppercase()
                        ?.let { "provider_status=$it" },
                ).joinToString(" ").ifBlank { null }
                is ProviderResponseParseException -> current.safeContext?.takeIf(safeResponseContextPattern::matches)
                else -> null
            }
            add(current::class.simpleName.orEmpty() + detail?.let { "($it)" }.orEmpty())
            current = current.cause
        }
    }
    return details.joinToString(" -> ").ifBlank { "Throwable" }
}

/** Mirrors only the already-safe failure summary into the private diagnostic store. */
fun Throwable.recordProviderFailure(
    provider: String,
    modelId: String? = null,
    requestContext: ProviderRequestDiagnosticContext? = null,
) {
    DiagnosticLogStore.record(
        DiagnosticEventKind.PROVIDER_FAILURE,
        providerFailureDiagnosticFields(provider, modelId, requestContext),
    )
}

internal fun Throwable.providerFailureDiagnosticFields(
    provider: String,
    modelId: String? = null,
    requestContext: ProviderRequestDiagnosticContext? = null,
): Map<DiagnosticField, DiagnosticValue> {
    val failure = this
    val diagnostic = failure.safeFailureDiagnostic()
    val httpException = failure.findHttpException()
    val privateDiagnostic = privateFailureDiagnosticDetail(failure).orEmpty()
    val privateStatus = SAFE_PRIVATE_PROVIDER_STATUS_PATTERN.find(privateDiagnostic)?.groupValues?.get(1)
    val reason = httpException?.providerStatus?.lowercase()
        ?: SAFE_PROVIDER_DETAIL_PATTERN.find(diagnostic)?.groupValues?.get(1)
        ?: privateStatus?.lowercase()
        ?: "request_failed"
    val fields = buildMap {
        requestContext?.source?.let { put(DiagnosticField.SOURCE, DiagnosticValue.EnumValue(it)) }
        put(DiagnosticField.PROVIDER, DiagnosticValue.EnumValue(provider))
        put(DiagnosticField.REASON, DiagnosticValue.EnumValue(reason))
        httpException?.statusCode?.let {
            put(DiagnosticField.STATUS_CODE, DiagnosticValue.NumberValue(it.toLong()))
        }
        privateFailureStatusCodeOrHttp(failure)?.let {
            if (httpException?.statusCode == null) {
                put(DiagnosticField.STATUS_CODE, DiagnosticValue.NumberValue(it.toLong()))
            }
        }
        httpException?.providerStatus?.let {
            put(DiagnosticField.PROVIDER_STATUS, DiagnosticValue.EnumValue(it))
        } ?: privateStatus?.let {
            put(DiagnosticField.PROVIDER_STATUS, DiagnosticValue.EnumValue(it))
        }
        if (provider == "google" || provider == "gemini_oauth") {
            httpException?.googleErrorReason?.let {
                put(DiagnosticField.GOOGLE_ERROR_REASON, DiagnosticValue.EnumValue(it))
            }
            httpException?.googleErrorDomain?.let {
                put(DiagnosticField.GOOGLE_ERROR_DOMAIN, DiagnosticValue.EnumValue(it))
            }
        }
        httpException?.takeIf { it.statusCode == 400 }?.let { badRequest ->
            badRequest.violationCount?.let {
                put(DiagnosticField.VIOLATION_COUNT, DiagnosticValue.NumberValue(it))
            }
            badRequest.protocolPath?.let {
                put(DiagnosticField.PROTOCOL_PATH, DiagnosticValue.ProtocolPathValue(it))
            }
            badRequest.unknownSchemaKey?.let {
                put(DiagnosticField.UNKNOWN_SCHEMA_KEY, DiagnosticValue.SchemaKeyValue(it))
            }
        }
        modelId?.let { put(DiagnosticField.MODEL_ID, DiagnosticValue.ModelIdValue(it)) }
        requestContext?.let {
            put(DiagnosticField.TOOL_COUNT, DiagnosticValue.NumberValue(it.toolCount.toLong()))
            put(DiagnosticField.MCP_TOOL_COUNT, DiagnosticValue.NumberValue(it.mcpToolCount.toLong()))
        }
        put(DiagnosticField.EXCEPTION_TYPES, DiagnosticLogStore.exceptionTypes(failure))
    }
    return fields
}

fun Throwable.recordProviderFailure(provider: String, params: TextGenerationParams) =
    recordProviderFailure(provider, params.model.id.toString(), params.diagnosticContext)

private data class GoogleStructureError(val path: String, val reason: String)

// Google can echo arguments, user text and tool names in error.message. Emit constants only.
private fun googleStructureError(message: String): GoogleStructureError? {
    val text = message.lowercase().replace("_", "").replace(" ", "")
    return when {
        "thoughtsignature" in text -> GoogleStructureError("contents.parts.thought_signature", "INVALID_THOUGHT_SIGNATURE")
        "functionresponse" in text -> GoogleStructureError("contents.parts.function_response", "INVALID_FUNCTION_RESPONSE")
        "functioncall" in text -> GoogleStructureError("contents.parts.function_call", "INVALID_FUNCTION_CALL")
        "role" in text || "userturn" in text || "modelturn" in text ->
            GoogleStructureError("contents.role", "INVALID_TURN_ROLE")
        "parts" in text -> GoogleStructureError("contents.parts", "INVALID_PARTS")
        "contents" in text -> GoogleStructureError("contents", "INVALID_CONTENTS")
        "functiondeclarations" in text -> GoogleStructureError("tools.function_declarations", "INVALID_FUNCTION_DECLARATION")
        "systeminstruction" in text -> GoogleStructureError("system_instruction", "INVALID_SYSTEM_INSTRUCTION")
        "generationconfig" in text -> GoogleStructureError("generation_config", "INVALID_GENERATION_CONFIG")
        else -> null
    }
}
private fun JsonObject.googleBadRequestDetails(): GoogleBadRequestDiagnostics? {
    val details = get("details") as? JsonArray ?: return null
    val badRequest = details.filterIsInstance<JsonObject>().firstOrNull { detail ->
        detail["@type"].textOrNull()?.endsWith("google.rpc.BadRequest", ignoreCase = true) == true
    } ?: return null
    val violations = (badRequest["fieldViolations"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    if (violations.isEmpty()) return null
    val firstPath = violations.firstNotNullOfOrNull { violation ->
        violation["field"].textOrNull()?.let(::normalizeGoogleProtocolPath)
    }
    val unknownName = violations.firstNotNullOfOrNull { violation ->
        violation["description"].textOrNull()
            ?.let(UNKNOWN_SCHEMA_NAME_PATTERN::find)
            ?.groupValues?.getOrNull(1)
    }
    return GoogleBadRequestDiagnostics(
        violationCount = violations.size.toLong(),
        protocolPath = firstPath,
        unknownSchemaKey = unknownName,
    )
}

internal fun normalizeGoogleProtocolPath(value: String): String? {
    if (value.length !in 1..MAX_GOOGLE_FIELD_PATH_LENGTH) return null
    val indexedPath = value.replace(INDEXED_PATH_SEGMENT, "")
    var afterProperties = false
    val normalized = indexedPath.split('.').filter(String::isNotBlank).map { segment ->
        if (afterProperties) {
            afterProperties = false
            return@map "*"
        }
        val compact = segment.filter(Char::isLetterOrDigit).lowercase()
        val protocolSegment = when (compact) {
            "functionresponse" -> "function_response"
            "functioncall" -> "function_call"
            "thoughtsignature" -> "thought_signature"
            "systeminstruction" -> "system_instruction"
            "generationconfig" -> "generation_config"
            "contents", "parts", "role" -> compact
            "functiondeclarations" -> "function_declarations"
            "anyof" -> "any_of"
            "oneof" -> "one_of"
            "minitems" -> "min_items"
            "maxitems" -> "max_items"
            "minlength" -> "min_length"
            "maxlength" -> "max_length"
            "request", "tools", "parameters", "properties", "required", "type", "format", "enum",
            "items", "nullable", "description", "minimum", "maximum" -> compact
            else -> "*"
        }
        afterProperties = protocolSegment == "properties"
        protocolSegment
    }
    return normalized.takeIf { it.isNotEmpty() }?.joinToString(".")
}

private fun privateFailureStatusCodeOrHttp(error: Throwable): Int? =
    Regex("http_status=([0-9]{3})").find(privateFailureDiagnosticDetail(error).orEmpty())
        ?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 100..599 }

private data class GoogleBadRequestDiagnostics(
    val violationCount: Long,
    val protocolPath: String?,
    val unknownSchemaKey: String?,
)

private val SAFE_PROVIDER_DETAIL_PATTERN = Regex("provider_(?:code|type)=([A-Za-z0-9_.-]{1,64})")
private val SAFE_PRIVATE_PROVIDER_STATUS_PATTERN = Regex("provider_status=([A-Z_]{1,64})")
private val UNKNOWN_SCHEMA_NAME_PATTERN = Regex("(?i)\\bunknown name\\s*[:=]?\\s*[`'\"]?([A-Za-z0-9_${'$'}]{1,32})(?![-A-Za-z0-9_${'$'}.])")
private val INDEXED_PATH_SEGMENT = Regex("\\[[0-9]{1,6}]")
private const val MAX_GOOGLE_FIELD_PATH_LENGTH = 512
private const val MAX_PROVIDER_ERROR_BODY_BYTES = 64L * 1024L
