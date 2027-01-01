package me.rerere.rikkahub.data.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class GenerationTimingReportTest {
    private val events = """
        {"event":"request_send_timing","fields":{"step_id":12,"request_start_ms":140,"request_body_write_ms":627,"response_headers_wait_ms":463,"response_headers_ms":1320,"size_bytes":820031,"status_code":200}}
        {"event":"request_send_timing","fields":{"step_id":13,"response_headers_ms":10,"status_code":400}}
        {"event":"request_send_timing","fields":{"step_id":13,"response_headers_ms":130,"request_body_write_ms":0,"size_bytes":70}}
        {"event":"generation_stage","fields":{"stage":"generation_summary","step_id":12,"source":"Normal","first_token_ms":1450,"first_emitted_text_ms":1470,"after_first_token_ms":50,"duration_ms":1500,"audio_history_hits":17,"audio_history_misses":0,"audio_bytes":0,"image_bytes":509792,"output_tokens":22}}
        {"event":"generation_stage","fields":{"stage":"generation_summary","step_id":13,"source":"VoiceCall","first_token_ms":150,"duration_ms":180}}
    """.trimIndent()

    @Test
    fun archiveAndPlainTextPairInterleavedSendsWithTheCorrectGeneration() {
        val contents = DiagnosticBundleContents("{}", events, "{}", "")
        val report = checkNotNull(generationTimingReport(events))
        val call = report.substringAfter("step_id=13").substringBefore("step_id=12")
        assertTrue(call.contains("发送 2 网络  请求体=70  写入=0"))
        assertTrue(call.contains("写入=0"))
        assertTrue(call.contains("响应头到首字=20"))
        assertFalse(call.contains("请求体=820031"))
        val chat = report.substringAfter("step_id=12")
        for (metric in listOf("请求体=820031", "写入=627", "写完到响应头=463", "响应头到首字=130",
            "历史转写命中=17", "原声=0", "首字后=50", "图片=509792", "输出=22")) {
            assertTrue(metric, metric in chat)
        }
        val output = ByteArrayOutputStream()
        DiagnosticBundleExporter.writeZip(output, contents)
        val entries = ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes().decodeToString())
                }
            }
        }
        assertEquals(events, entries["events.jsonl"])
        assertEquals(report, entries["generation_timing.txt"])
        assertTrue(DiagnosticBundleExporter.formatTextReport(contents, 0).contains(report))
    }

    @Test
    fun missingPhasesAndUntrustedTextNeverBecomeMeasurements() {
        val source = """
            {"event":"request_send_timing","fields":{"size_bytes":1}}
            {"event":"generation_stage","fields":{"stage":"generation_summary","step_id":1,"source":"PRIVATE","first_token_ms":"123","output_tokens":"PRIVATE"}}
            {"event":"request_send_timing","fields":{"step_id":2,"request_body_write_ms":-1,"response_headers_ms":305}}
            {"event":"generation_stage","fields":{"stage":"generation_summary","step_id":2,"first_token_ms":300,"model_id":"PRIVATE"}}
            {"event":"request_send_timing"
        """.trimIndent()
        val text = checkNotNull(generationTimingReport(source))
        assertTrue("首字=300" in text)
        for (bad in listOf("PRIVATE", "写入=", "响应头到首字=", "请求体=1", "首字=123", "输出=")) {
            assertFalse(bad, bad in text)
        }
        assertNull(generationTimingReport("""{"event":"app_start"}"""))
    }
}
