package me.rerere.rikkahub.data.diagnostics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid
import me.rerere.rikkahub.personal.heartbeat.*
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.ai.ui.McpTaskStepKind
import me.rerere.ai.ui.McpTaskStepRecord
import me.rerere.rikkahub.data.mcp.McpTaskDiagnostics
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.ai.ui.UIMessagePart
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class DiagnosticBundleExporterTest {
    @Test
    fun exportedPolicyUsesConfiguredPolicyWithoutServerDetails() {
        val server = McpServerConfig.StreamableHTTPServer(url = "https://private.invalid/secret")
        for ((policy, expected) in mapOf(
            McpToolLoadingPolicy.AUTO to "auto",
            McpToolLoadingPolicy.ALWAYS_FULL to "always_full",
            McpToolLoadingPolicy.ALWAYS_ON_DEMAND to "always_on_demand",
        )) {
            val config = DiagnosticBundleExporter.configurationSummary(
                Settings(mcpToolLoadingPolicy = policy, mcpServers = listOf(server))
            )
            assertEquals(expected, config.getValue("mcp_tool_loading_policy").jsonPrimitive.content)
            assertTrue("private.invalid" !in config.toString())
        }
    }

    @Test
    fun featureMetricsSurviveBothExportFormats() {
        val metrics = mapOf(
            "heartbeat" to """{"handshake_retry_attempted":true,"handshake_retry_succeeded":false}""",
            "mcp_polling" to """{"successful_ticks":0,"silent_pause":true,"error_category":"connection"}""",
            "text_log" to """{"tag":"VoiceCallFlow","hangup_dismiss_ms":10,"hangup_background_persist_ms":980}""",
            "generation_stage" to """{"stage":"voice_materialization","voice_reply_transcript_stripped":true,"inline_translation_attached":true}""",
        )
        val events = metrics.entries.joinToString("\n") { (event, fields) ->
            """{"event":"$event","fields":$fields}"""
        }
        val contents = DiagnosticBundleContents("{}", events, "{}", "")
        val report = DiagnosticBundleExporter.formatTextReport(contents, 0)
        metrics.values.forEach { assertTrue(report.contains(it)) }
        val bytes = ByteArrayOutputStream()
        DiagnosticBundleExporter.writeZip(bytes, contents)
        ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { zip ->
            while (checkNotNull(zip.nextEntry).name != "events.jsonl") zip.closeEntry()
            assertEquals(events, zip.readBytes().decodeToString())
        }
    }

    private val speechFailure = """{"event":"minimax_speech","fields":{"status_code":200,"speech_outcome":"provider_error","provider_code":1002}}"""

    @Test
    fun taskSnapshotExportsOnlyCountersAndIgnoresLateSummaryCompletions() {
        val secret = "private-session-tool-arguments-or-output"
        val server = Uuid.random()
        val window = Uuid.random()
        val queue = McpPollingCoordinator(1L)
        val stats = PollStats(PollTarget(server, secret), queue) { "a".repeat(24) }
        fun startSession(session: String): String {
            queue.accept(buildJsonObject {
                put("sessionId", session)
                put("sessionTitle", secret)
                put("hasMaterial", true)
            }, listOf(UIMessagePart.Text(secret)))
            stats.event("tick_buffered", has = true)
            stats.event("inference_triggered", conversationId = window)
            return checkNotNull(queue.taskId)
        }
        val task = McpTaskRecord(
            taskId = startSession(secret), serverId = server.toString(), serverName = secret,
            sessionTitle = secret, startedAtMs = 100, promptTokens = 100, cachedTokens = 60,
            completionTokens = 20, totalTokens = 120, toolCallCount = 2, failedToolCallCount = 1,
            rollingNotes = listOf("<task_note>$secret</task_note>"),
            steps = listOf(McpTaskStepRecord(
                id = secret, timestampMs = 101, kind = McpTaskStepKind.TOOL,
                toolName = secret, argumentsJson = secret, summaryText = secret, outputText = secret,
            )),
        )
        try {
            stats.cardUpdated(task, window, delivered = false, notificationAction = "no_reply")
            val compressed = task.copy(summary = secret)
            val summaryFinished = checkNotNull(McpTaskDiagnostics.onSummary)
            summaryFinished(window, compressed, true)
            val snapshot = McpPollingDiagnostics.snapshot()
            assertEquals("generic", snapshot.getValue("protocol_format").jsonPrimitive.content)
            assertTrue(snapshot.getValue("cache_prefix_shared").jsonPrimitive.boolean)
            assertTrue(snapshot.getValue("session_summary_compressed").jsonPrimitive.boolean)
            for ((name, expected) in mapOf(
                "prompt_tokens" to 100, "cached_tokens" to 60, "completion_tokens" to 20,
                "total_tokens" to 120, "cache_hit_pct" to 60, "tool_call_count" to 2,
                "failed_tool_count" to 1, "note_count" to 1,
            )) {
                assertEquals(expected, snapshot.getValue("session_$name").jsonPrimitive.int)
            }
            val contents = DiagnosticBundleContents("{}", "", buildJsonObject {
                put("mcpPolling", snapshot)
            }.toString(), "")
            val report = DiagnosticBundleExporter.formatTextReport(contents, 0)
            assertTrue("session_total_tokens" in report)
            for (forbidden in listOf(secret, "<task_note>", task.taskId, server.toString(), window.toString())) {
                assertTrue(forbidden !in report && forbidden !in snapshot.toString())
            }
            stats.event("inference_triggered", conversationId = Uuid.random())
            summaryFinished(window, compressed, true)
            assertTrue(!McpPollingDiagnostics.snapshot().getValue("session_summary_compressed").jsonPrimitive.boolean)
            startSession("next")
            summaryFinished(window, compressed, true)
            val fresh = McpPollingDiagnostics.snapshot()
            assertEquals(0, fresh.getValue("session_total_tokens").jsonPrimitive.int)
            assertTrue(!fresh.getValue("session_summary_compressed").jsonPrimitive.boolean)
        } finally {
            stats.event("stopped", "mcp_disabled")
        }
    }

    @Test
    fun pollingAndScheduleReportsKeepMetricsAndOnlyTheLatestHashedTarget() {
        val server = Uuid.random()
        val secret = "192.168.1.5/private-token"
        val conversation = Uuid.random()
        val tag = "0123456789abcdef01234567"
        val queue = McpPollingCoordinator(100L)
        val stats = PollStats(PollTarget(server, secret), queue) { id ->
            if (id == conversation) tag else "a".repeat(24)
        }
        stats.event("inference_triggered", conversationId = Uuid.random())
        stats.event("inference_skipped_busy")
        repeat(25) { queue.failed("remote_tool") }
        stats.event("tick_failed")
        val paused = McpPollingDiagnostics.snapshot()
        assertEquals(30, paused.getValue("backoff_poll_sec").jsonPrimitive.int)
        assertEquals("a".repeat(24), paused.getValue("conversation_tag").jsonPrimitive.content)
        queue.accept(buildJsonObject { put("open-watch-cinema/bridgeHasMaterial", true) },
            listOf(UIMessagePart.Text(secret), UIMessagePart.Image("data:image/png;base64,secret")))
        stats.event("tick_buffered", has = true, meta = true)
        stats.event("inference_triggered", conversationId = conversation)
        stats.memoriesLoaded = 3
        stats.event("inference_pass")
        val watching = McpPollingDiagnostics.snapshot()
        assertEquals("legacy_cinema", watching.getValue("protocol_format").jsonPrimitive.content)
        assertTrue(watching.getValue("watch_session_active").jsonPrimitive.boolean)
        assertTrue(watching.getValue("watch_started_at_ms").jsonPrimitive.content.toLong() > 0L)
        assertEquals(3, watching.getValue("memories_loaded_count").jsonPrimitive.int)
        stats.event("stopped", "mcp_disabled")
        val poll = McpPollingDiagnostics.snapshot()
        assertEquals(10, poll.getValue("backoff_poll_sec").jsonPrimitive.int)
        assertEquals(tag, poll.getValue("conversation_tag").jsonPrimitive.content)
        val plans = scheduleSnapshot(listOf(
            HeartbeatSchedulePlan(label = secret, wakeAtMillis = listOf(90L)),
            HeartbeatSchedulePlan(enabled = false, wakeAtMillis = listOf(10L)),
        ))
        assertEquals(2, plans.getValue("totalCount").jsonPrimitive.int)
        assertEquals(1, plans.getValue("enabledCount").jsonPrimitive.int)
        assertEquals(90, plans.getValue("nextWakeAtMs").jsonPrimitive.int)
        assertTrue(poll.keys.containsAll(listOf("active", "serverIdHash", "tickToolName", "startedAtMs",
            "expiresAtMs", "pollIntervalSec", "minInferenceIntervalSec", "totalTicks", "materialTicks",
            "skippedTicks", "inferenceCount", "passCount", "repliedCount", "consecutiveErrors",
            "lastTickAtMs", "lastInferenceAtMs", "lastStopReason", "successful_ticks", "silent_pause", "error_category")))
        val snapshot = buildJsonObject { put("mcpPolling", poll); put("heartbeatSchedules", plans) }
        val contents = DiagnosticBundleContents("{}", "", snapshot.toString(), "")
        val report = DiagnosticBundleExporter.formatTextReport(contents, 0)
        assertTrue(report.contains("MCP polling:") && report.contains("Heartbeat schedules:"))
        assertTrue(report.contains("mcp_disabled"))
        assertTrue(!report.contains("manual_notification"))
        assertTrue(!poll.getValue("watch_session_active").jsonPrimitive.boolean)
        assertEquals(0, poll.getValue("watch_started_at_ms").jsonPrimitive.int)
        assertTrue(tag in report)
        for (forbidden in listOf(secret, "data:image", server.toString(), conversation.toString(), "desireState")) {
            assertTrue(forbidden !in report)
        }
        for (invalidTag in listOf(conversation.toString(), null)) {
            val other = PollStats(PollTarget(server, secret), queue) { id ->
                if (id == conversation) tag else invalidTag ?: error("salt unavailable")
            }
            other.event("inference_triggered", conversationId = conversation)
            other.event("inference_triggered", conversationId = Uuid.random())
            other.event("stopped", "manual_notification")
            assertEquals("", McpPollingDiagnostics.snapshot().getValue("conversation_tag").jsonPrimitive.content)
        }
    }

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
