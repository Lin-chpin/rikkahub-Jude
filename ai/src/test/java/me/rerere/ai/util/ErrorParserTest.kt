package me.rerere.ai.util

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderRequestDiagnosticContext
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticValue
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorParserTest {
    @Test
    fun audioCapabilityRejectionSurvivesHttpAndSseWithoutRetainingPrivateText() {
        val body = """{"error":{"message":"Audio input is not supported by this model. private recording"}}"""
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1).code(400).message("Bad Request").body(body.toResponseBody()).build()
        val streamed = (Json.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject).reportedProviderError()!!
        for (error in listOf(streamed, streamed.withHttpStatus(response) as HttpException, response.toHttpException())) {
            assertEquals(me.rerere.common.http.AudioInputError.UNSUPPORTED, error.audioInputError)
            assertFalse(error.message.orEmpty().contains("private"))
            assertFalse(error.safeFailureDiagnostic().contains("private"))
        }
    }

    @Test
    fun standaloneDetailIsRecognizedAtTheHttpSuccessBoundary() {
        fun error(body: String) = (Json.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject).reportedProviderError()
        assertEquals("VOICE_NOT_FOUND", error("""{"detail":{"status":"voice_not_found"}}""")?.providerStatus)
        assertEquals(null, error("""{"detail":{"status":"voice_not_found"},"choices":[]}"""))
        assertEquals(null, error("""{"detail":{"status":1}}"""))
        assertEquals(null, error("""{"detail":{"status":"ok"}}"""))
    }

    @Test
    fun structuredBusinessFailuresSurviveSuccessfulHttpAndStreamingHandshake() {
        val body = """{"base_resp":{"status_code":2054,"status_msg":"private input"}}"""
        val parsed = (Json.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject).reportedProviderError()!!
        assertEquals("2054", parsed.providerCode)
        assertTrue(parsed.miniMaxError)
        assertEquals(null, parsed.statusCode)
        assertFalse(parsed.safeFailureDiagnostic().contains("private input"))
        val response = Response.Builder().request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        response.use {
            val failure = it.streamProviderError(IllegalStateException("Invalid content-type: application/json"))
            assertEquals("2054", failure?.providerCode)
            assertEquals(body, it.body.string())
        }
        for (normal in listOf("""{"error":null}""", """{"base_resp":{"status_code":0}}""", """{"choices":[]}""")) {
            assertEquals(null, (Json.parseToJsonElement(normal) as kotlinx.serialization.json.JsonObject).reportedProviderError())
        }
    }


    @Test
    fun googleBadRequestMessageIsReducedToProtocolConstantsBeforeLogging() {
        val body = """{"error":{"message":"Function call turn must come after a user turn: private-input"}}"""
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .body(body.toResponseBody())
            .build()
        val fields = response.toHttpException(readFromPeekBody = true, googleResponse = true)
            .providerFailureDiagnosticFields("gemini_oauth")
        assertEquals(DiagnosticValue.ProtocolPathValue("contents.parts.function_call"), fields[DiagnosticField.PROTOCOL_PATH])
        assertEquals(DiagnosticValue.EnumValue("INVALID_FUNCTION_CALL"), fields[DiagnosticField.GOOGLE_ERROR_REASON])
        assertFalse(fields.toString().contains("private-input"))
        assertEquals(body, response.body.string())
        assertEquals(null, Json.parseToJsonElement(body).parseErrorDetail(429, googleResponse = true).protocolPath)
        val unknown = Json.parseToJsonElement("""{"error":{"message":"private-input"}}""")
        assertEquals(null, unknown.parseErrorDetail(400, googleResponse = true).googleErrorReason)
    }
    @Test
    fun `structured provider error fields and HTTP status survive wrapping`() {
        val parsed = Json.parseToJsonElement(
            """{"error":{"code":"rate_limit_exceeded","type":"rate_limit_error","message":"slow down"}}"""
        ).parseErrorDetail()
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(429)
            .message("Too Many Requests")
            .body("{}".toResponseBody())
            .build()

        val wrapped = parsed.withHttpStatus(response) as HttpException

        assertEquals("Provider reported an error", wrapped.message)
        assertEquals(429, wrapped.statusCode)
        assertEquals("rate_limit_exceeded", wrapped.providerCode)
        assertEquals("rate_limit_error", wrapped.providerType)
        assertEquals(parsed, wrapped.cause)
    }

    @Test
    fun `malformed provider body is not copied into exception message or diagnostics`() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .body("private response content".toResponseBody())
            .build()

        val error = response.toHttpException()

        assertEquals(400, error.statusCode)
        assertFalse(error.message.orEmpty().contains("private response content"))
        assertFalse(error.safeFailureDiagnostic().contains("private response content"))
        assertTrue(error.cause is ProviderResponseParseException)
        assertTrue(error.cause?.cause is SerializationException)
        assertTrue(error.safeFailureDiagnostic().contains(error.cause?.cause?.javaClass?.simpleName.orEmpty()))
    }

    @Test
    fun `safe failure diagnostics keep status and allowlisted fields but omit messages`() {
        val error = HttpException(
            "private message",
            statusCode = 429,
            providerCode = "rate_limit_exceeded",
            providerType = "rate_limit_error",
        )

        val detail = error.safeFailureDiagnostic()

        assertTrue(detail.contains("http=429"))
        assertTrue(detail.contains("provider_code=rate_limit_exceeded"))
        assertTrue(detail.contains("provider_type=rate_limit_error"))
        assertFalse(detail.contains("private message"))
    }

    @Test
    fun `response parse diagnostics keep safe content type only`() {
        val error = ProviderResponseParseException(
            "invalid content type with secret parameter",
            IllegalStateException("raw response details"),
            safeContext = "content_type=text/plain",
        )
        val diagnostic = error.safeFailureDiagnostic()

        assertTrue(diagnostic.contains("content_type=text/plain"))
        assertFalse(diagnostic.contains("secret"))
        assertFalse(diagnostic.contains("raw response details"))
    }

    @Test
    fun `provider fields survive nested cause wrapping without treating provider code as HTTP status`() {
        val providerError = Json.parseToJsonElement(
            """{"error":{"code":429,"type":"rate_limit_error","message":"slow down"}}"""
        ).parseErrorDetail()
        val parseStage = ProviderResponseParseException("event wrapper", IllegalStateException("outer", providerError))
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(502)
            .message("Bad Gateway")
            .body("{}".toResponseBody())
            .build()

        val wrapped = parseStage.withHttpStatus(response) as HttpException

        assertEquals(null, providerError.statusCode)
        assertEquals(502, wrapped.statusCode)
        assertEquals("429", wrapped.providerCode)
        assertEquals("rate_limit_error", wrapped.providerType)
    }

    @Test
    fun `non Google provider status does not turn numeric provider code into HTTP status`() {
        val parsed = Json.parseToJsonElement(
            """{"error":{"code":429,"status":"RATE_LIMITED","type":"rate_limit_error"}}"""
        ).parseErrorDetail()

        assertEquals(null, parsed.statusCode)
        assertEquals("429", parsed.providerCode)
        assertEquals("RATE_LIMITED", parsed.providerStatus)
    }

    @Test
    fun `unsafe provider identifiers and provider messages are not exposed`() {
        val parsed = Json.parseToJsonElement(
            """{"error":{"code":"contains private data","type":"invalid_request","message":"bad request"}}"""
        ).parseErrorDetail()

        assertEquals("Provider reported an error", parsed.message)
        assertEquals(null, parsed.providerCode)
        assertEquals("invalid_request", parsed.providerType)
        assertEquals(null, Json.parseToJsonElement(
            """{"error":{"code":"sk-live-secret-value","type":"api_key_secret"}}""",
        ).parseErrorDetail().providerCode)
    }

    @Test
    fun `Google BadRequest metadata keeps only protocol path skeleton and safe schema key`() {
        val body = """{
          "error": {
            "code": 400,
            "status": "INVALID_ARGUMENT",
            "message": "private response text",
            "details": [{
              "@type": "type.googleapis.com/google.rpc.BadRequest",
              "fieldViolations": [
                {
                  "field": "request.tools[0].functionDeclarations[0].parameters.properties.private_customer.oneOf[1].type",
                  "description": "Unknown name \"nullable\" in private response text"
                },
                {
                  "field": "request.tools[0].functionDeclarations[0].parameters.properties.other.required",
                  "description": "another private response detail"
                }
              ]
            }]
          }
        }""".trimIndent()

        val parsed = Json.parseToJsonElement(body).parseErrorDetail()

        assertEquals(400, parsed.statusCode)
        assertEquals("INVALID_ARGUMENT", parsed.providerStatus)
        assertEquals(2L, parsed.violationCount)
        assertEquals(
            "request.tools.function_declarations.parameters.properties.*.one_of.type",
            parsed.protocolPath,
        )
        assertEquals("nullable", parsed.unknownSchemaKey)
        assertFalse(parsed.protocolPath.orEmpty().contains("private_customer"))
        assertFalse(parsed.safeFailureDiagnostic().contains("private response"))
        assertEquals(
            "request.tools.function_declarations.parameters.properties.*.type",
            normalizeGoogleProtocolPath(
                "request.tools[0].functionDeclarations[0].parameters.properties.required.type",
            ),
        )

        val rateLimit = Json.parseToJsonElement(
            """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[{
              "@type":"type.googleapis.com/google.rpc.BadRequest",
              "fieldViolations":[{"field":"request.tools.nullable","description":"Unknown name nullable"}]
            }]}}""",
        ).parseErrorDetail()
        assertEquals(null, rateLimit.violationCount)
        assertEquals(null, rateLimit.protocolPath)
        assertEquals(null, rateLimit.unknownSchemaKey)

        val invalidSchemaName = Json.parseToJsonElement(
            """{"error":{"code":400,"details":[{"@type":"type.googleapis.com/google.rpc.BadRequest",
              "fieldViolations":[{"field":"request.tools.nullable","description":"Unknown name 'unsafe-key'"}]}]}}""",
        ).parseErrorDetail()
        assertEquals(null, invalidSchemaName.unknownSchemaKey)
    }

    @Test
    fun `suppressed Google HTTP response can be safely parsed without consuming the body`() {
        val body = """{"error":{"code":400,"status":"INVALID_ARGUMENT","details":[{
          "@type":"type.googleapis.com/google.rpc.BadRequest",
          "fieldViolations":[{"field":"request.tools[0].functionDeclarations[0].parameters.nullable",
            "description":"Unknown name 'nullable'"}]
        }]}}""".trimIndent()
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .body(body.toResponseBody())
            .build()

        val parsed = response.toHttpException(readFromPeekBody = true)

        assertEquals("INVALID_ARGUMENT", parsed.providerStatus)
        assertEquals(1L, parsed.violationCount)
        assertEquals("nullable", parsed.unknownSchemaKey)
        assertEquals(body, response.body?.string())
    }

    @Test
    fun `Google ErrorInfo reaches provider failure fields through HTTP and stream error wrappers`() {
        val body = """{"error":{"code":403,"status":"PERMISSION_DENIED","message":"private response", "details":[
          {"@type":"other/ErrorInfo","reason":"WRONG_REASON","domain":"wrong.example"},
          {"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"ACCESS_TOKEN_SCOPE_INSUFFICIENT",
            "domain":"googleapis.com","metadata":{"consumer":"private-project"}}
        ]}}"""
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(403)
            .message("Forbidden")
            .body(body.toResponseBody())
            .build()
        val fromHttp = response.toHttpException(readFromPeekBody = true)
        val fromStream = Json.parseToJsonElement(body).parseErrorDetail().withHttpStatus(response) as HttpException

        for (error in listOf(fromHttp, fromStream)) {
            val fields = error.providerFailureDiagnosticFields("gemini_oauth")
            assertEquals(DiagnosticValue.EnumValue("PERMISSION_DENIED"), fields[DiagnosticField.PROVIDER_STATUS])
            assertEquals(DiagnosticValue.EnumValue("ACCESS_TOKEN_SCOPE_INSUFFICIENT"), fields[DiagnosticField.GOOGLE_ERROR_REASON])
            assertEquals(DiagnosticValue.EnumValue("googleapis.com"), fields[DiagnosticField.GOOGLE_ERROR_DOMAIN])
            assertFalse(fields.toString().contains("private"))
        }
        assertEquals(body, response.body?.string())
    }

    @Test
    fun `Google ErrorInfo fields are optional and require the matching detail type`() {
        val fields = Json.parseToJsonElement("""{"error":{"code":403,"details":[
          null, {"@type":"type.googleapis.com/google.rpc.BadRequest","reason":"SERVICE_DISABLED"},
          {"@type":"type.googleapis.com/google.rpc.ErrorInfo","domain":"googleapis.com"}
        ]}}""").parseErrorDetail().providerFailureDiagnosticFields("google")
        assertFalse(DiagnosticField.GOOGLE_ERROR_REASON in fields)
        assertEquals(DiagnosticValue.EnumValue("googleapis.com"), fields[DiagnosticField.GOOGLE_ERROR_DOMAIN])

        val withoutErrorInfo = Json.parseToJsonElement("""{"error":{"code":403,"details":[
          {"@type":"other/ErrorInfo","reason":"SERVICE_DISABLED","domain":"googleapis.com"}
        ]}}""").parseErrorDetail().providerFailureDiagnosticFields("google")
        assertFalse(DiagnosticField.GOOGLE_ERROR_REASON in withoutErrorInfo)
        assertFalse(DiagnosticField.GOOGLE_ERROR_DOMAIN in withoutErrorInfo)
    }

    @Test
    fun `manually supplied provider status is filtered before diagnostic rendering`() {
        val error = HttpException("private", providerStatus = "customer secret")

        assertFalse(error.safeFailureDiagnostic().contains("customer secret"))
    }

    @Test
    fun `provider failure fields correlate request context and limit Google details to 400`() {
        val context = ProviderRequestDiagnosticContext("Heartbeat", toolCount = 18, mcpToolCount = 18)
        val badRequest = HttpException(
            "private error message",
            statusCode = 400,
            providerStatus = "INVALID_ARGUMENT",
            violationCount = 2,
            protocolPath = "request.tools.function_declarations.parameters.*.type",
            unknownSchemaKey = "nullable",
        )

        val fields = badRequest.providerFailureDiagnosticFields(
            provider = "gemini_oauth",
            modelId = "123e4567-e89b-12d3-a456-426614174000",
            requestContext = context,
        )

        assertEquals(DiagnosticValue.EnumValue("Heartbeat"), fields[DiagnosticField.SOURCE])
        assertEquals(DiagnosticValue.EnumValue("gemini_oauth"), fields[DiagnosticField.PROVIDER])
        assertEquals(DiagnosticValue.EnumValue("INVALID_ARGUMENT"), fields[DiagnosticField.PROVIDER_STATUS])
        assertEquals(DiagnosticValue.NumberValue(18), fields[DiagnosticField.TOOL_COUNT])
        assertEquals(DiagnosticValue.NumberValue(18), fields[DiagnosticField.MCP_TOOL_COUNT])
        assertEquals(DiagnosticValue.NumberValue(2), fields[DiagnosticField.VIOLATION_COUNT])
        assertEquals(
            DiagnosticValue.ProtocolPathValue("request.tools.function_declarations.parameters.*.type"),
            fields[DiagnosticField.PROTOCOL_PATH],
        )
        assertFalse(fields.toString().contains("private error message"))

        val rateLimit = HttpException(
            "private error message",
            statusCode = 429,
            providerStatus = "RESOURCE_EXHAUSTED",
            violationCount = 2,
            protocolPath = "request.tools.function_declarations.parameters.*.type",
            unknownSchemaKey = "nullable",
        ).providerFailureDiagnosticFields("gemini_oauth", requestContext = context)
        assertFalse(DiagnosticField.VIOLATION_COUNT in rateLimit)
        assertFalse(DiagnosticField.PROTOCOL_PATH in rateLimit)
        assertFalse(DiagnosticField.UNKNOWN_SCHEMA_KEY in rateLimit)
    }

    @Test
    fun `429 HTTP responses preserve structured retry delay and quota reset timestamp without leaking body`() {
        val body = """{
          "error": {
            "code": 429,
            "status": "RESOURCE_EXHAUSTED",
            "message": "private quota message",
            "details": [
              {
                "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                "reason": "QUOTA_EXCEEDED",
                "metadata": {
                  "quotaResetTimeStamp": "2026-12-11T13:30:00Z",
                  "quotaResetDelay": "2h15m"
                }
              }
            ]
          }
        }""".trimIndent()
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(429)
            .message("Too Many Requests")
            .header("Retry-After", "45")
            .body(body.toResponseBody())
            .build()

        val parsed = response.toHttpException(readFromPeekBody = true)

        assertEquals(429, parsed.statusCode)
        assertEquals("RESOURCE_EXHAUSTED", parsed.providerStatus)
        assertEquals("2026-12-11T13:30:00Z", parsed.quotaResetAt)
        assertEquals(8100L, parsed.retryAfterSeconds)
        assertFalse(parsed.message.orEmpty().contains("private quota message"))

        val headerOnly = Response.Builder()
            .request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1)
            .code(429)
            .message("Too Many Requests")
            .header("x-ratelimit-reset-requests", "1m30s")
            .body("non-json secret".toResponseBody())
            .build()
            .toHttpException()
        assertEquals(429, headerOnly.statusCode)
        assertEquals(90L, headerOnly.retryAfterSeconds)
        assertFalse(headerOnly.message.orEmpty().contains("non-json secret"))
    }
}
