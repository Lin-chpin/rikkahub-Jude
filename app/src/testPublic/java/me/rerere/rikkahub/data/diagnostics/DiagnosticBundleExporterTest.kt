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
    @Test
    fun zipContainsAllRequiredFilesAndUtf8Contents() {
        val contents = DiagnosticBundleContents(
            summaryJson = "{\"app_version\":\"test\"}",
            eventsJsonl = "{\"event\":\"app_start\"}\n",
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

    @Test
    fun filenameUsesTheShanghaiCalendarDate() {
        assertEquals("20261130-120000", DiagnosticBundleExporter.timestampForFile(1_796_011_200_000L))
    }
}
