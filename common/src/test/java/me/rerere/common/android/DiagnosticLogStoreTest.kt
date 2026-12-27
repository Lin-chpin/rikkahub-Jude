package me.rerere.common.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DiagnosticLogStoreTest {
    @Test
    fun miniMaxSpeechKeepsTerminalStateAndCountsWithoutResponseText() {
        val kind = DiagnosticEventKind.MINIMAX_SPEECH
        val fields = sanitizeFields(kind, mapOf(
            DiagnosticField.TRACE_ID to DiagnosticValue.NumberValue(42),
            DiagnosticField.SPEECH_OUTCOME to DiagnosticValue.EnumValue("empty_terminal"),
            DiagnosticField.RESPONSE_FORMAT to DiagnosticValue.EnumValue("sse"),
            DiagnosticField.STATUS_CODE to DiagnosticValue.NumberValue(200),
            DiagnosticField.PROVIDER_CODE to DiagnosticValue.NumberValue(0),
            DiagnosticField.PACKET_STATUS to DiagnosticValue.NumberValue(2),
            DiagnosticField.PARSED_CHUNKS to DiagnosticValue.NumberValue(1),
            DiagnosticField.SIZE_BYTES to DiagnosticValue.NumberValue(4653),
            DiagnosticField.DURATION_MS to DiagnosticValue.NumberValue(375),
            DiagnosticField.HOST to DiagnosticValue.HostValue("private.example"),
        ))
        val root = Files.createTempDirectory("diagnostic-minimax").toFile()
        val writer = DiagnosticLogWriter(root)
        try {
            writer.append(DiagnosticRecord(sequence = 0, timestampMillis = 1, kind = kind, fields = fields))
            writer.flushSync()
            val record = Json.parseToJsonElement(writer.readEventsJsonl().trim()) as JsonObject
            assertEquals(JsonPrimitive("minimax_speech"), record["event"])
            assertEquals(Json.parseToJsonElement(
                """{"trace_id":42,"speech_outcome":"empty_terminal","response_format":"sse","status_code":200,
                    "provider_code":0,"packet_status":2,"parsed_chunks":1,"size_bytes":4653,"duration_ms":375}"""
            ), record["fields"])
        } finally {
            writer.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun miniMaxSpeechRejectsUntrustedLabelsAndOutOfRangeNumbers() {
        val fields = mapOf(
            DiagnosticField.TRACE_ID to DiagnosticValue.NumberValue(0),
            DiagnosticField.SPEECH_OUTCOME to DiagnosticValue.EnumValue("secret"),
            DiagnosticField.RESPONSE_FORMAT to DiagnosticValue.EnumValue("secret.api.key"),
            DiagnosticField.STATUS_CODE to DiagnosticValue.NumberValue(600),
            DiagnosticField.PROVIDER_CODE to DiagnosticValue.NumberValue(100000),
            DiagnosticField.PACKET_STATUS to DiagnosticValue.NumberValue(-1),
            DiagnosticField.PARSED_CHUNKS to DiagnosticValue.NumberValue(-1),
            DiagnosticField.SIZE_BYTES to DiagnosticValue.NumberValue(-1),
            DiagnosticField.DURATION_MS to DiagnosticValue.NumberValue(-1),
        )
        assertTrue(sanitizeFields(DiagnosticEventKind.MINIMAX_SPEECH, fields).isEmpty())
        val providerFailure = mapOf(
            DiagnosticField.SPEECH_OUTCOME to DiagnosticValue.EnumValue("provider_error"),
            DiagnosticField.RESPONSE_FORMAT to DiagnosticValue.EnumValue("json"),
            DiagnosticField.PROVIDER_CODE to DiagnosticValue.NumberValue(1008),
        )
        assertEquals(providerFailure.keys, sanitizeFields(DiagnosticEventKind.MINIMAX_SPEECH, providerFailure).keys)
        assertTrue(sanitizeFields(DiagnosticEventKind.TEXT_LOG, providerFailure).isEmpty())
    }

    @Test
    fun generationSummaryPersistsOnlyTypedRequestStatistics() {
        val fields = mapOf(
            DiagnosticField.SOURCE to DiagnosticValue.EnumValue("Moments"),
            DiagnosticField.INPUT_TOKENS to DiagnosticValue.NotReported,
            DiagnosticField.CACHED_TOKENS to DiagnosticValue.NumberValue(0),
            DiagnosticField.CONVERSATION_TAG to DiagnosticValue.ConversationTagValue("0123456789abcdef01234567"),
            DiagnosticField.TURN to DiagnosticValue.NumberValue(8),
            DiagnosticField.TOOL_CONTINUATION_INDEX to DiagnosticValue.NumberValue(1),
            DiagnosticField.TOOL_RESULT_BYTES to DiagnosticValue.NumberValue(230),
            DiagnosticField.HISTORY_TEXT_BYTES to DiagnosticValue.NumberValue(-1),
        )
        val sanitized = sanitizeFields(DiagnosticEventKind.GENERATION_STAGE, fields)
        assertEquals(JsonPrimitive("Moments"), sanitized[DiagnosticField.SOURCE])
        assertEquals(JsonPrimitive("未上报"), sanitized[DiagnosticField.INPUT_TOKENS])
        assertEquals(JsonPrimitive(0L), sanitized[DiagnosticField.CACHED_TOKENS])
        assertEquals(JsonPrimitive("0123456789abcdef01234567"), sanitized[DiagnosticField.CONVERSATION_TAG])
        assertEquals(JsonPrimitive(8L), sanitized[DiagnosticField.TURN])
        assertEquals(JsonPrimitive(1L), sanitized[DiagnosticField.TOOL_CONTINUATION_INDEX])
        assertEquals(JsonPrimitive(230L), sanitized[DiagnosticField.TOOL_RESULT_BYTES])
        assertFalse(DiagnosticField.HISTORY_TEXT_BYTES in sanitized)
        assertEquals(setOf(DiagnosticField.SOURCE), sanitizeFields(DiagnosticEventKind.TEXT_LOG, fields).keys)
    }

    @Test
    fun sentinelAccessibilitySignalsRetainTypedBooleans() {
        val fields = mapOf(
            DiagnosticField.STATE to DiagnosticValue.EnumValue("unbound"),
            DiagnosticField.SERVICE_READY to DiagnosticValue.BooleanValue(false),
            DiagnosticField.ENABLED_BY_MANAGER to DiagnosticValue.BooleanValue(true),
            DiagnosticField.SETTINGS_SECURE_FOUND to DiagnosticValue.BooleanValue(false),
            DiagnosticField.SETTINGS_SECURE_READABLE to DiagnosticValue.BooleanValue(false),
        )
        val sanitized = sanitizeFields(DiagnosticEventKind.SENTINEL_ACCESSIBILITY, fields)
        assertEquals(
            mapOf(
                DiagnosticField.STATE to JsonPrimitive("unbound"),
                DiagnosticField.SERVICE_READY to JsonPrimitive(false),
                DiagnosticField.ENABLED_BY_MANAGER to JsonPrimitive(true),
                DiagnosticField.SETTINGS_SECURE_FOUND to JsonPrimitive(false),
                DiagnosticField.SETTINGS_SECURE_READABLE to JsonPrimitive(false),
            ),
            sanitized,
        )
        assertTrue(sanitizeFields(DiagnosticEventKind.HTTP_REQUEST, fields - DiagnosticField.STATE).isEmpty())
    }
    @Test
    fun ringRotatesAcrossTwoBoundedJsonlFilesAndExportsChronologically() {
        val root = Files.createTempDirectory("diagnostic-ring-test").toFile()
        val directory = File(root, "diagnostics")
        val writer = DiagnosticLogWriter(directory, maxBytesPerFile = 300)
        try {
            repeat(10) { index ->
                val fields = sanitizeFields(
                    DiagnosticEventKind.APP_START,
                    mapOf(
                        DiagnosticField.SOURCE to DiagnosticValue.EnumValue("cold_start_$index"),
                        DiagnosticField.COUNT to DiagnosticValue.NumberValue(index.toLong()),
                    ),
                )
                writer.append(
                    DiagnosticRecord(
                        sequence = 0,
                        timestampMillis = index.toLong(),
                        kind = DiagnosticEventKind.APP_START,
                        fields = fields,
                    ),
                )
            }
            writer.flushSync()

            val files = listOf(File(directory, "events-0.jsonl"), File(directory, "events-1.jsonl"))
            assertTrue(files.all(File::isFile))
            assertTrue(files.all { it.length() <= 300L })
            assertTrue(files.sumOf { it.length() } <= 600L)

            val lines = writer.readEventsJsonl().trim().lines()
            val sequences = lines.map { line ->
                val json = Json.parseToJsonElement(line) as JsonObject
                (json.getValue("sequence") as JsonPrimitive).content.toLong()
            }
            assertEquals(sequences.sorted(), sequences)
            assertEquals(sequences.distinct().size, sequences.size)
            assertTrue(lines.last().contains("\"count\":9"))
            assertFalse(lines.joinToString("\n").contains("\"count\":0"))
        } finally {
            writer.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun sanitizationDropsUnknownAndContentShapedValues() {
        val safeFields = sanitizeFields(
            DiagnosticEventKind.HTTP_REQUEST,
            mapOf(
                DiagnosticField.HOST to DiagnosticValue.HostValue("api.example.com"),
                DiagnosticField.PATH to DiagnosticValue.PathValue(
                    "/v1/models/gemini-2.5-flash:generateContent?key=super-secret-query",
                ),
                DiagnosticField.METHOD to DiagnosticValue.EnumValue("post"),
                DiagnosticField.STATUS_CODE to DiagnosticValue.NumberValue(200),
                DiagnosticField.DURATION_MS to DiagnosticValue.NumberValue(18),
                DiagnosticField.MODEL_ID to DiagnosticValue.ModelIdValue("sk-0123456789abcdef0123456789"),
                DiagnosticField.TAG to DiagnosticValue.EnumValue("chat-message-body"),
                DiagnosticField.REASON to DiagnosticValue.EnumValue("message body is private"),
            ),
        )
        val record = DiagnosticRecord(
            sequence = 1,
            timestampMillis = 2,
            kind = DiagnosticEventKind.HTTP_REQUEST,
            fields = safeFields,
        )
        val root = Files.createTempDirectory("diagnostic-sanitize-test").toFile()
        val writer = DiagnosticLogWriter(root)
        try {
            writer.append(record)
            writer.flushSync()
            val json = writer.readEventsJsonl()
            assertTrue(json.contains("api.example.com"))
            assertTrue(json.contains("gemini-2.5-flash:generateContent"))
            assertTrue(json.contains("\"method\":\"POST\""))
            assertFalse(json.contains("super-secret-query"))
            assertFalse(json.contains("0123456789abcdef"))
            assertFalse(json.contains("chat-message-body"))
            assertFalse(json.contains("message body is private"))
        } finally {
            writer.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun textLogSummaryRejectsFreeTextAndKeepsSafeModelId() {
        val fields = sanitizeFields(
            DiagnosticEventKind.TEXT_LOG,
            mapOf(
                DiagnosticField.TAG to DiagnosticValue.EnumValue("GenerationHandler"),
                DiagnosticField.MESSAGE_LENGTH to DiagnosticValue.NumberValue(512),
                DiagnosticField.REASON to DiagnosticValue.EnumValue("private chat sentence"),
                DiagnosticField.MODEL_ID to DiagnosticValue.ModelIdValue("gpt-4.1"),
            ),
        )

        assertEquals(
            setOf(DiagnosticField.TAG, DiagnosticField.MESSAGE_LENGTH, DiagnosticField.MODEL_ID),
            fields.keys,
        )
        assertFalse(fields.toString().contains("private chat sentence"))
        assertTrue(fields.toString().contains("gpt-4.1"))
    }

    @Test
    fun textLogExtractsOnlyTypedAllowlistedKeyValueSummaries() {
        val extracted = extractSafeLogFields(
            "stage=request_started state=running http=429 durationMs=123 count=2 " +
                "modelId=gpt-4.1 toolName=mcp__search host=api.example.com " +
                "path=/v1/models/gpt-4.1:generateContent?api_key=secret body=private-text free text",
        )
        val fields = sanitizeFields(DiagnosticEventKind.TEXT_LOG, extracted)
        val encodedValues = fields.values.joinToString(" ") { it.content }

        assertEquals(
            setOf(
                DiagnosticField.STAGE,
                DiagnosticField.STATE,
                DiagnosticField.STATUS_CODE,
                DiagnosticField.DURATION_MS,
                DiagnosticField.COUNT,
                DiagnosticField.MODEL_ID,
                DiagnosticField.TOOL_NAME,
                DiagnosticField.HOST,
                DiagnosticField.PATH,
            ),
            fields.keys,
        )
        assertTrue(encodedValues.contains("api.example.com"))
        assertTrue(encodedValues.contains("gpt-4.1:generateContent"))
        assertFalse(encodedValues.contains("secret"))
        assertFalse(encodedValues.contains("private-text"))
        assertFalse(encodedValues.contains("free"))
    }

    @Test
    fun textLogRejectsUnregisteredEnumLikeValues() {
        val fields = extractSafeLogFields(
            "stage=private_message state=the_user_is_home reason=my_secret source=personal_name",
        )

        assertTrue(fields.isEmpty())
    }

    @Test
    fun directEventsRejectUnregisteredEnumAndTagValues() {
        val appStartFields = sanitizeFields(
            DiagnosticEventKind.APP_START,
            mapOf(DiagnosticField.SOURCE to DiagnosticValue.EnumValue("private_note")),
        )
        val textLogFields = sanitizeFields(
            DiagnosticEventKind.TEXT_LOG,
            mapOf(
                DiagnosticField.TAG to DiagnosticValue.EnumValue("user_label"),
                DiagnosticField.STAGE to DiagnosticValue.EnumValue("request_started"),
            ),
        )

        assertTrue(appStartFields.isEmpty())
        assertEquals(setOf(DiagnosticField.STAGE), textLogFields.keys)
    }

    @Test
    fun googleTurnFailureRetainsOnlySafeStructure() {
        val fields = sanitizeFields(DiagnosticEventKind.PROVIDER_FAILURE, mapOf(
            DiagnosticField.GOOGLE_ERROR_REASON to DiagnosticValue.EnumValue("INVALID_FUNCTION_CALL"),
            DiagnosticField.PROTOCOL_PATH to DiagnosticValue.ProtocolPathValue("contents.parts.function_call"),
        ))
        assertEquals("INVALID_FUNCTION_CALL", fields[DiagnosticField.GOOGLE_ERROR_REASON]?.content)
        assertEquals("contents.parts.function_call", fields[DiagnosticField.PROTOCOL_PATH]?.content)
    }
    @Test
    fun googleErrorInfoOnlyKeepsAllowlistedValuesOnProviderFailures() {
        val safe = mapOf(
            DiagnosticField.GOOGLE_ERROR_REASON to DiagnosticValue.EnumValue("SERVICE_DISABLED"),
            DiagnosticField.GOOGLE_ERROR_DOMAIN to DiagnosticValue.EnumValue("googleapis.com"),
        )
        val fields = sanitizeFields(DiagnosticEventKind.PROVIDER_FAILURE, safe)
        assertEquals("SERVICE_DISABLED", fields[DiagnosticField.GOOGLE_ERROR_REASON]?.content)
        assertEquals("googleapis.com", fields[DiagnosticField.GOOGLE_ERROR_DOMAIN]?.content)
        assertTrue(sanitizeFields(DiagnosticEventKind.TEXT_LOG, safe).isEmpty())

        val unknown = sanitizeFields(
            DiagnosticEventKind.PROVIDER_FAILURE,
            mapOf(
                DiagnosticField.GOOGLE_ERROR_REASON to DiagnosticValue.EnumValue("PRIVATE_ACCOUNT_IDENTIFIER"),
                DiagnosticField.GOOGLE_ERROR_DOMAIN to DiagnosticValue.EnumValue("private.googleapis.com"),
            ),
        )
        assertTrue(unknown.isEmpty())
    }

    @Test
    fun knownGenerationTimingStagesKeepTheirLabels() {
        val stages = listOf(
            "output_transforms_finished",
            "provider_text_consumed",
            "model_first_text",
            "provider_stream_collected",
        )

        val retainedStages = stages.mapNotNull { stage ->
            sanitizeFields(
                DiagnosticEventKind.GENERATION_STAGE,
                mapOf(DiagnosticField.STAGE to DiagnosticValue.EnumValue(stage)),
            )[DiagnosticField.STAGE]?.content
        }

        assertEquals(stages, retainedStages)
    }

    @Test
    fun voiceSpeedAndWidgetErrorsSurviveDiagnosticFiltering() {
        val flow = createTextLogRecord("VoiceCallFlow", "elapsedMs=80 queued speed=1.05")
        assertEquals("1.05", flow?.fields?.get(DiagnosticField.SPEED)?.content)
        assertNull(createTextLogRecord("VoiceCallFlow", "speed=1.05secret"))
        assertNull(createTextLogRecord("VoiceCallFlow", "speed=1.45"))
        val widget = createTextLogRecord("InteractiveWidget", "stage=widget_js_error line=12 count=3")
        assertEquals("12", widget?.fields?.get(DiagnosticField.LINE)?.content)
        assertEquals("widget_js_error", widget?.fields?.get(DiagnosticField.STAGE)?.content)
    }

    @Test
    fun textLogDropsOnlyTagAndLengthShells() {
        assertNull(createTextLogRecord("AIRequest", "conversation=private-id event=start"))

        val structured = createTextLogRecord("CompressionDiagnostics", "count=3 stage=completed")

        assertNotNull(structured)
        assertEquals(
            setOf(DiagnosticField.TAG, DiagnosticField.MESSAGE_LENGTH, DiagnosticField.COUNT, DiagnosticField.STAGE),
            structured?.fields?.keys,
        )
    }

    @Test
    fun textLogWriterOmitsHistoricalEmptyShellsButKeepsStructuredRecords() {
        val root = Files.createTempDirectory("diagnostic-empty-text-log-test").toFile()
        val writer = DiagnosticLogWriter(root)
        try {
            writer.append(
                DiagnosticRecord(
                    sequence = 0,
                    timestampMillis = 1,
                    kind = DiagnosticEventKind.TEXT_LOG,
                    fields = mapOf(
                        DiagnosticField.TAG to JsonPrimitive("AIRequest"),
                        DiagnosticField.MESSAGE_LENGTH to JsonPrimitive(64),
                    ),
                ),
            )
            writer.append(
                DiagnosticRecord(
                    sequence = 0,
                    timestampMillis = 2,
                    kind = DiagnosticEventKind.TEXT_LOG,
                    fields = mapOf(
                        DiagnosticField.TAG to JsonPrimitive("Heartbeat"),
                        DiagnosticField.MESSAGE_LENGTH to JsonPrimitive(80),
                        DiagnosticField.REASON to JsonPrimitive("request_failed"),
                    ),
                ),
            )
            writer.flushSync()

            val exported = writer.readEventsJsonl()

            assertFalse(exported.contains("AIRequest"))
            assertTrue(exported.contains("Heartbeat"))
            assertTrue(exported.contains("request_failed"))
            assertEquals(1, exported.trim().lines().size)
        } finally {
            writer.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun generationStageExportKeepsOnlySummaryAndKeyMilestones() {
        val root = Files.createTempDirectory("diagnostic-generation-stage-test").toFile()
        val writer = DiagnosticLogWriter(root)
        try {
            writer.append(
                DiagnosticRecord(
                    sequence = 0,
                    timestampMillis = 1,
                    kind = DiagnosticEventKind.GENERATION_STAGE,
                    fields = mapOf(DiagnosticField.STAGE to JsonPrimitive("text_before_transforms")),
                ),
            )
            writer.append(
                DiagnosticRecord(
                    sequence = 0,
                    timestampMillis = 2,
                    kind = DiagnosticEventKind.GENERATION_STAGE,
                    fields = mapOf(DiagnosticField.STAGE to JsonPrimitive("provider_first_chunk_consumed")),
                ),
            )
            writer.append(
                DiagnosticRecord(
                    sequence = 0,
                    timestampMillis = 3,
                    kind = DiagnosticEventKind.GENERATION_STAGE,
                    fields = sanitizeFields(
                        DiagnosticEventKind.GENERATION_STAGE,
                        mapOf(
                            DiagnosticField.STAGE to DiagnosticValue.EnumValue("generation_summary"),
                            DiagnosticField.INPUT_TOKENS to DiagnosticValue.NotReported,
                            DiagnosticField.CACHED_TOKENS to DiagnosticValue.NumberValue(0),
                        ),
                    ),
                ),
            )
            writer.flushSync()

            val exported = writer.readEventsJsonl()

            assertFalse(exported.contains("text_before_transforms"))
            assertTrue(exported.contains("provider_first_chunk_consumed"))
            assertTrue(exported.contains("generation_summary"))
            assertEquals(2, exported.trim().lines().size)
            val summary = Json.parseToJsonElement(exported.trim().lines().last()) as JsonObject
            val fields = summary.getValue("fields") as JsonObject
            assertEquals(JsonPrimitive("未上报"), fields["input_tokens"])
            assertEquals(JsonPrimitive(0L), fields["cached_tokens"])
        } finally {
            writer.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun providerEndpointActionsArePreservedAndUnknownActionsAreRedacted() {
        fun sanitizedPath(path: String): String? = sanitizeFields(
            DiagnosticEventKind.HTTP_REQUEST,
            mapOf(DiagnosticField.PATH to DiagnosticValue.PathValue(path)),
        )[DiagnosticField.PATH]?.content

        assertEquals("/v1internal:streamGenerateContent", sanitizedPath("/v1internal:streamGenerateContent"))
        assertEquals(
            "/v1beta/models/gemini-2.5-flash:streamGenerateContent",
            sanitizedPath("/v1beta/models/gemini-2.5-flash:streamGenerateContent"),
        )
        assertEquals("/v1internal:[redacted]", sanitizedPath("/v1internal:privateAction"))
        assertEquals("/v1internal:[redacted]", sanitizedPath("/v1internal:streamGenerateContent:private"))
    }

    @Test
    fun protocolPathAndUnknownSchemaKeyAcceptOnlyBoundedProtocolShapes() {
        assertEquals(
            "request.tools.function_declarations.parameters.properties.*.one_of.type",
            sanitizeProtocolPath("request.tools.function_declarations.parameters.properties.*.one_of.type"),
        )
        assertNull(sanitizeProtocolPath("request.tools.private_customer_name.parameters"))

        val validKey = sanitizeFields(
            DiagnosticEventKind.PROVIDER_FAILURE,
            mapOf(DiagnosticField.UNKNOWN_SCHEMA_KEY to DiagnosticValue.SchemaKeyValue("nullable")),
        )
        val invalidKey = sanitizeFields(
            DiagnosticEventKind.PROVIDER_FAILURE,
            mapOf(DiagnosticField.UNKNOWN_SCHEMA_KEY to DiagnosticValue.SchemaKeyValue("schema-key")),
        )

        assertEquals("nullable", validKey[DiagnosticField.UNKNOWN_SCHEMA_KEY]?.content)
        assertFalse(DiagnosticField.UNKNOWN_SCHEMA_KEY in invalidKey)
    }

    @Test
    fun faviconRequestsAreFilteredWithoutMatchingSimilarCustomHosts() {
        assertTrue(isFaviconRequest("favicone.com", "/favicon.ico"))
        assertTrue(isFaviconRequest("assets.favicone.com", "/icon.png"))
        assertTrue(isFaviconRequest("www.example.com", "/s2/favicons/123"))
        assertFalse(isFaviconRequest("api.favicon-proxy.example.com", "/v1/chat/completions"))
        assertFalse(isFaviconRequest("api.example.com", "/v1/chat/completions"))
    }

    @Test
    fun historicalFaviconRequestsAreRemovedFromExport() {
        val root = Files.createTempDirectory("diagnostic-favicon-export-test").toFile()
        val writer = DiagnosticLogWriter(root)
        try {
            writer.append(
                DiagnosticRecord(
                    sequence = 0,
                    timestampMillis = 1,
                    kind = DiagnosticEventKind.HTTP_REQUEST,
                    fields = mapOf(
                        DiagnosticField.HOST to JsonPrimitive("favicone.com"),
                        DiagnosticField.PATH to JsonPrimitive("/favicon.ico"),
                        DiagnosticField.METHOD to JsonPrimitive("GET"),
                    ),
                ),
            )
            writer.append(
                DiagnosticRecord(
                    sequence = 0,
                    timestampMillis = 2,
                    kind = DiagnosticEventKind.HTTP_REQUEST,
                    fields = mapOf(
                        DiagnosticField.HOST to JsonPrimitive("favicone.com"),
                        DiagnosticField.METHOD to JsonPrimitive("GET"),
                    ),
                ),
            )
            writer.append(
                DiagnosticRecord(
                    sequence = 0,
                    timestampMillis = 3,
                    kind = DiagnosticEventKind.HTTP_REQUEST,
                    fields = mapOf(
                        DiagnosticField.PATH to JsonPrimitive("/s2/favicons/123"),
                        DiagnosticField.METHOD to JsonPrimitive("GET"),
                    ),
                ),
            )
            writer.append(
                DiagnosticRecord(
                    sequence = 0,
                    timestampMillis = 4,
                    kind = DiagnosticEventKind.HTTP_REQUEST,
                    fields = mapOf(
                        DiagnosticField.HOST to JsonPrimitive("api.example.com"),
                        DiagnosticField.PATH to JsonPrimitive("/v1/chat/completions"),
                        DiagnosticField.METHOD to JsonPrimitive("POST"),
                    ),
                ),
            )
            writer.flushSync()

            val exported = writer.readEventsJsonl()

            assertFalse(exported.contains("favicone.com"))
            assertFalse(exported.contains("/s2/favicons/123"))
            assertTrue(exported.contains("api.example.com"))
            assertEquals(1, exported.trim().lines().size)
        } finally {
            writer.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun requestAndProviderFailureEventsKeepCorrelatedAllowlistedFields() {
        val requestFields = sanitizeFields(
            DiagnosticEventKind.AI_REQUEST,
            mapOf(
                DiagnosticField.STAGE to DiagnosticValue.EnumValue("request_started"),
                DiagnosticField.RESULT to DiagnosticValue.EnumValue("started"),
                DiagnosticField.SOURCE to DiagnosticValue.EnumValue("VoiceCall"),
                DiagnosticField.MODEL_ID to DiagnosticValue.ModelIdValue("123e4567-e89b-12d3-a456-426614174000"),
                DiagnosticField.TOOL_COUNT to DiagnosticValue.NumberValue(18),
                DiagnosticField.MCP_TOOL_COUNT to DiagnosticValue.NumberValue(18),
            ),
        )
        val failureFields = sanitizeFields(
            DiagnosticEventKind.PROVIDER_FAILURE,
            mapOf(
                DiagnosticField.SOURCE to DiagnosticValue.EnumValue("Heartbeat"),
                DiagnosticField.PROVIDER to DiagnosticValue.EnumValue("gemini_oauth"),
                DiagnosticField.PROVIDER_STATUS to DiagnosticValue.EnumValue("INVALID_ARGUMENT"),
                DiagnosticField.STATUS_CODE to DiagnosticValue.NumberValue(400),
                DiagnosticField.MODEL_ID to DiagnosticValue.ModelIdValue("123e4567-e89b-12d3-a456-426614174000"),
                DiagnosticField.TOOL_COUNT to DiagnosticValue.NumberValue(18),
                DiagnosticField.MCP_TOOL_COUNT to DiagnosticValue.NumberValue(18),
                DiagnosticField.VIOLATION_COUNT to DiagnosticValue.NumberValue(2),
                DiagnosticField.PROTOCOL_PATH to DiagnosticValue.ProtocolPathValue(
                    "request.tools.function_declarations.parameters.properties.*.one_of.type",
                ),
                DiagnosticField.UNKNOWN_SCHEMA_KEY to DiagnosticValue.SchemaKeyValue("nullable"),
            ),
        )

        assertEquals("VoiceCall", requestFields[DiagnosticField.SOURCE]?.content)
        assertEquals(18L, requestFields[DiagnosticField.MCP_TOOL_COUNT]?.content?.toLong())
        assertEquals("Heartbeat", failureFields[DiagnosticField.SOURCE]?.content)
        assertEquals("INVALID_ARGUMENT", failureFields[DiagnosticField.PROVIDER_STATUS]?.content)
        assertEquals(2L, failureFields[DiagnosticField.VIOLATION_COUNT]?.content?.toLong())
        assertEquals("nullable", failureFields[DiagnosticField.UNKNOWN_SCHEMA_KEY]?.content)

        val sentinelFields = sanitizeFields(
            DiagnosticEventKind.SENTINEL,
            mapOf(
                DiagnosticField.STAGE to DiagnosticValue.EnumValue("sentinel_tool_call"),
                DiagnosticField.STATE to DiagnosticValue.EnumValue("running"),
                DiagnosticField.SOURCE to DiagnosticValue.EnumValue("heartbeat"),
            ),
        )
        assertEquals("sentinel_tool_call", sentinelFields[DiagnosticField.STAGE]?.content)
        assertEquals("running", sentinelFields[DiagnosticField.STATE]?.content)
    }

    @Test
    fun generationSummaryKeepsRequestTimingAndResult() {
        val fields = sanitizeFields(
            DiagnosticEventKind.GENERATION_STAGE,
            mapOf(
                DiagnosticField.STAGE to DiagnosticValue.EnumValue("generation_summary"),
                DiagnosticField.SOURCE to DiagnosticValue.EnumValue("Normal"),
                DiagnosticField.MODEL_ID to DiagnosticValue.ModelIdValue("123e4567-e89b-12d3-a456-426614174000"),
                DiagnosticField.DURATION_MS to DiagnosticValue.NumberValue(1_400),
                DiagnosticField.FIRST_TOKEN_MS to DiagnosticValue.NumberValue(320),
                DiagnosticField.RESULT to DiagnosticValue.EnumValue("failure"),
            ),
        )

        assertEquals("generation_summary", fields[DiagnosticField.STAGE]?.content)
        assertEquals("Normal", fields[DiagnosticField.SOURCE]?.content)
        assertEquals(1_400L, fields[DiagnosticField.DURATION_MS]?.content?.toLong())
        assertEquals(320L, fields[DiagnosticField.FIRST_TOKEN_MS]?.content?.toLong())
        assertEquals("failure", fields[DiagnosticField.RESULT]?.content)
    }
}
