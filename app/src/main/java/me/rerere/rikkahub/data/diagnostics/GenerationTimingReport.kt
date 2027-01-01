package me.rerere.rikkahub.data.diagnostics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private data class TimingStep(
    val at: Long?,
    val sends: MutableList<JsonObject> = mutableListOf(),
    var summary: JsonObject? = null,
)

private fun JsonObject.metric(key: String): Long? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }

private fun JsonObject.label(key: String) = (get(key) as? JsonPrimitive)?.content

/** Only join by local step ID. Overlapping chats and retries cannot be paired by timestamp. */
internal fun generationTimingReport(jsonl: String): String? {
    val steps = linkedMapOf<Long, TimingStep>()
    for (line in jsonl.lineSequence()) {
        if ("request_send_timing" !in line && "generation_summary" !in line) continue
        val event = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: continue
        val fields = event["fields"] as? JsonObject ?: continue
        val id = fields.metric("step_id") ?: continue
        fun step() = steps.getOrPut(id) { TimingStep(event.metric("timestamp_ms")) }
        when (event.label("event")) {
            "request_send_timing" -> step().sends += fields
            "generation_stage" -> if (fields.label("stage") == "generation_summary") step().summary = fields
        }
    }
    if (steps.isEmpty()) return null
    val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
    return buildString {
        appendLine("=== 最近 30 个生成步骤（北京时间，耗时单位 ms，大小单位 B） ===")
        appendLine("编号对应 events.jsonl 的 step_id。同一步可以有多次发送。缺失项表示未观测到。")
        appendLine("写入仅计客户端写请求体。写完到响应头包含网络、中转和上游等待，无法分离服务端推理。")
        appendLine("首字为收到首段模型文本，可能包含转写。发出正文指应用发出文本事件。首字后耗时包括流收尾。")
        appendLine("连接含 TLS。音频准备包含在请求前准备中。重试的起点均相对本步开始，不能相加。")
        for ((id, step) in steps.entries.toList().takeLast(30).asReversed()) {
            val summary = step.summary
            val source = when (summary?.label("source") ?: step.sends.firstOrNull()?.label("source")) {
                "Normal" -> "聊天"
                "VoiceCall" -> "通话"
                "Heartbeat" -> "心跳"
                else -> "生成"
            }
            val result = when (summary?.label("result")) {
                "success" -> "成功"
                "cancelled" -> "取消"
                "failure" -> "失败"
                "empty_output" -> "空输出"
                "aborted_repetition" -> "重复中止"
                else -> ""
            }
            appendLine()
            appendLine("${step.at?.let { time.format(Date(it)) }.orEmpty()} $source $result  step_id=$id")
            fun row(title: String, vararg values: Pair<String, Long?>) {
                val metrics = values.mapNotNull { (label, n) -> n?.let { "$label=$it" } }
                if (metrics.isNotEmpty()) appendLine("  $title  ${metrics.joinToString("  ")}")
            }
            for ((index, send) in step.sends.withIndex()) {
                row("发送 ${index + 1} 准备", "请求起点" to send.metric("request_start_ms"),
                    "鉴权" to send.metric("auth_ms"), "构建" to send.metric("payload_build_ms"),
                    "序列化" to send.metric("serialize_ms"), "排队" to send.metric("dispatch_queue_ms"),
                    "DNS" to send.metric("dns_ms"), "连接" to send.metric("connect_ms"), "TLS" to send.metric("tls_ms"))
                row("发送 ${index + 1} 网络", "请求体" to send.metric("size_bytes"), "写入" to send.metric("request_body_write_ms"),
                    "写完到响应头" to send.metric("response_headers_wait_ms"), "HTTP" to send.metric("status_code"))
            }
            if (summary == null) continue
            val first = summary.metric("first_token_ms")
            val headers = step.sends.lastOrNull()?.metric("response_headers_ms")
            val wait = if (first != null && headers != null && first >= headers) first - headers else null
            row("生成", "首块" to summary.metric("first_chunk_ms"), "响应头到首字" to wait,
                "首字" to first, "发出正文" to summary.metric("first_emitted_text_ms"),
                "首字后" to summary.metric("after_first_token_ms"), "总计" to summary.metric("duration_ms"))
            row("用量", "输入" to summary.metric("input_tokens"), "缓存命中" to summary.metric("cached_tokens"),
                "输出" to summary.metric("output_tokens"))
            row("请求内容", "原声" to summary.metric("audio_bytes"), "图片" to summary.metric("image_bytes"),
                "正文" to summary.metric("history_text_bytes"), "系统" to summary.metric("system_prompt_bytes"),
                "工具定义" to summary.metric("tool_definition_bytes"), "工具结果" to summary.metric("tool_result_bytes"))
            row("音频", "准备耗时" to summary.metric("audio_prepare_ms"),
                "历史转写命中" to summary.metric("audio_history_hits"), "历史转写缺失" to summary.metric("audio_history_misses"),
                "直传条数" to summary.metric("direct_audio_count"))
        }
    }
}
