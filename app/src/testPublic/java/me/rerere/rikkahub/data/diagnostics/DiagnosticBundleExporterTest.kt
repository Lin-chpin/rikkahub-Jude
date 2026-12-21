package me.rerere.rikkahub.data.diagnostics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class DiagnosticBundleExporterTest {
    private val speechFailure = """{"event":"minimax_speech","fields":{"status_code":200,"speech_outcome":"provider_error","provider_code":1002}}"""

    @Test
    fun zipContainsAllRequiredFilesAndUtf8Contents() {
        val contents = DiagnosticBundleContents(
            summaryJson = "{\"app_version\":\"test\"}",
            eventsJsonl = "{\"event\":\"app_start\"}\n$speechFailure\n",
            diagnosticsSnapshotJson = "{\"heartbeat_enabled\":true}",
            crashesText = "Crash 1\nIllegalStateException\n",
        )
        val output = ByteArrayOutputStream()

        DiagnosticBundleExporter.writeZip(output, contents)

        val entries = ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes().toString(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }
        assertEquals(
            setOf("summary.json", "events.jsonl", "diagnostics_snapshot.json", "crashes.txt"),
            entries.keys,
        )
        assertEquals(contents.summaryJson, entries["summary.json"])
        assertEquals(contents.eventsJsonl, entries["events.jsonl"])
        assertEquals(contents.diagnosticsSnapshotJson, entries["diagnostics_snapshot.json"])
        assertEquals(contents.crashesText, entries["crashes.txt"])
    }

    @Test
    fun summaryContainsOnlyRequestedMetadataAndRedactedConfigurationShape() {
        val config = Json.parseToJsonElement(
            """{"assistant_count":2,"provider_count":1,"compress_api_enabled":true}""",
        ).jsonObject
        val permissions = Json.parseToJsonElement("""{"notifications_enabled":false}""").jsonObject

        val summary = Json.parseToJsonElement(
            DiagnosticBundleExporter.buildSummaryJson(
                appVersion = "v1.2.1",
                androidVersion = "16",
                androidSdk = 36,
                manufacturer = "Example",
                model = "Device",
                roomVersion = 27,
                configSummary = config,
                permissions = permissions,
            ),
        ).jsonObject

        assertEquals("v1.2.1", summary["app_version"]?.jsonPrimitive?.content)
        assertEquals("16", summary["android_version"]?.jsonPrimitive?.content)
        assertEquals(27, summary["room_version"]?.jsonPrimitive?.int)
        assertEquals(true, summary["configuration"]?.jsonObject?.get("compress_api_enabled")?.jsonPrimitive?.boolean)
        assertEquals(false, summary["permissions"]?.jsonObject?.get("notifications_enabled")?.jsonPrimitive?.boolean)
        assertTrue("api_key" !in summary.toString().lowercase())
    }

    private fun report(events: String, crashes: String = "") = DiagnosticBundleExporter.formatTextReport(
        DiagnosticBundleContents("""{"app_version":"测试"}""", events, """{"heartbeat_enabled":true}""", crashes),
        1_796_011_200_000L,
    )

    @Test
    fun textKeepsCompleteRedactedSectionsAndShanghaiTime() {
        val crashes = "Crash 1\n异常\n" + "stack trace\n".repeat(500)
        val event = """{"event":"heartbeat","fields":{"result":"success"}}"""
        val text = report(event, crashes)
        assertTrue("2026-11-30 12:00:00 (Asia/Shanghai)" in text)
        assertTrue("=== 1. SUMMARY (summary.json) ===\n" + """{"app_version":"测试"}""" in text)
        assertTrue("=== 2. DIAGNOSTICS SNAPSHOT (diagnostics_snapshot.json) ===\n" + """{"heartbeat_enabled":true}""" in text)
        assertTrue("=== 3. RECENT CRASHES (crashes.txt) ===\n$crashes" in text)
        assertTrue("=== 5. RECENT EVENTS (events.jsonl) ===\n$event" in text)
        assertTrue("api_key" !in text.lowercase())
        assertEquals("text/plain", DiagnosticExportFormat.TEXT_REPORT.mimeType)
    }

    @Test
    fun foldsOnlyContiguousConnectedRunsWithIdenticalHealthyFields() {
        fun poll(time: Int, state: String = "connected", extra: String = "") =
            """{"timestamp_ms":$time,"event":"sentinel_accessibility","fields":{"state":"$state"$extra}}"""
        val other = """{"event":"heartbeat"}"""
        val rest = listOf(
            poll(4, "disconnected"), poll(5, "disconnected"), poll(6), other, other, poll(7),
            poll(8, extra = ""","count":1"""), poll(9, extra = ""","status_code":500"""),
            poll(10, extra = ""","status_code":500"""),
        )
        val text = report((listOf(poll(1), poll(2), poll(3)) + rest).joinToString("\n"))
        val lines = text.substringAfter("=== 5. RECENT EVENTS (events.jsonl) ===\n").trimEnd().lines()
        assertEquals(rest, lines.drop(1))
        val folded = Json.parseToJsonElement(lines.first()).jsonObject
        assertEquals(3, folded.getValue("folded_count").jsonPrimitive.int)
        assertEquals(1, folded.getValue("first_timestamp_ms").jsonPrimitive.int)
        assertEquals(3, folded.getValue("last_timestamp_ms").jsonPrimitive.int)
        assertTrue("Folded noise: 2" in text)
        val trailing = report(listOf(other, poll(11), poll(12)).joinToString("\n"))
        assertTrue(""""last_timestamp_ms":12""" in trailing)
        assertTrue("Recent events: 2" in trailing)
    }

    @Test
    fun earlierFailuresSurviveCountWindowAndErrorBurstsInSequenceOrder() {
        val errors = listOf(speechFailure, """{"event":"crash"}""", """{"event":"provider_failure"}""") +
            listOf(
                """"status_code":300""", """"status_code":199""", """"exception_types":["IOException"]""",
                """"failure_stage":"transport"""", """"voice_error":"timeout"""", """"result":"failed"""",
                """"state":"failure"""", """"state":"error"""", """"result":"timed_out"""",
                """"state":"empty_output"""", """"result":"aborted_repetition"""",
            ).map { """{"event":"test","fields":{$it}}""" } +
            List(101) { """{"event":"crash","sequence":$it}""" }
        val recent = List(800) { """{"event":"app_start","sequence":$it}""" }
        val routine = """{"event":"http_request","fields":{"status_code":299}}"""
        val text = report((errors + routine + recent).joinToString("\n"))
        val older = text.substringAfter("=== 4. OLDER ERRORS ===\n").substringBefore("=== 5.")
        assertEquals(errors, older.lines().filter { it.isNotBlank() })
        assertTrue("Omitted 1 older routine events" in text)
        assertTrue(routine !in text)
        assertTrue(text.endsWith(recent.joinToString("\n", postfix = "\n")))
    }

    @Test
    fun utf8ByteLimitKeepsWholeLinesAndRescuesOlderErrors() {
        val error = """{"event":"crash"}"""
        val line = """{"event":"test","fields":{"tag":"${"汉".repeat(1000)}"}}"""
        val text = report(error + "\n" + "$line\n".repeat(100))
        val kept = 180 * 1024 / "$line\n".toByteArray().size
        assertTrue("=== 4. OLDER ERRORS ===\n$error\n" in text)
        assertTrue("Omitted ${100 - kept} older routine events" in text)
        assertTrue(text.endsWith("$line\n".repeat(kept)))
    }

    @Test
    fun emptyEventsAndCrashesStillHaveSections() {
        val text = report("\n")
        assertTrue("Raw events: 0" in text)
        assertTrue("=== 3. RECENT CRASHES (crashes.txt) ===\n(none)" in text)
        assertTrue("OLDER ERRORS" !in text)
        assertTrue(text.endsWith("=== 5. RECENT EVENTS (events.jsonl) ===\n"))
    }

    @Test
    fun filenameUsesTheShanghaiCalendarDate() {
        assertEquals("20261130-120000", DiagnosticBundleExporter.timestampForFile(1_796_011_200_000L))
    }
}
