package me.rerere.common.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DiagnosticLogStoreTest {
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
}
