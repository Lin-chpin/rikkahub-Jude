package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestContextDiagnosticsTest {
    @Test
    fun longResponseHistoryKeepsOrderedWireAndHistoryBaselines() {
        val logs = mutableListOf<String>()
        val diagnostics = RequestContextDiagnostics { _, line -> logs.add(line) }
        val history = (1..500).joinToString(",") { """{"role":"user","content":"原文$it"}""" }
        for (instruction in listOf("A", "B")) {
            val body = Json.parseToJsonElement(
                """{"input":[{"role":"developer","content":"$instruction"},$history],"tools":[]}"""
            ).jsonObject
            diagnostics.begin("chat", "Normal", "Responses", "provider")
                .request(body, false, 0, false, null)
        }
        assertTrue(logs.any { "wireSharedItems=0 " in it && "historySharedItems=500 " in it })
        assertTrue(logs.any { "toolsHash=4f53cda18c2baa0c" in it })
        assertFalse(logs.any { "原文" in it })
    }

    @Test
    fun `ordinary baseline survives a private heartbeat and usage stays linked`() {
        val logs = mutableListOf<String>()
        val diagnostics = RequestContextDiagnostics { tag, message -> logs.add("$tag $message") }
        fun request(source: String, system: String, history: String, tool: String = "time") =
            diagnostics.begin("conversation", source, "ChatCompletions", "private-provider-key").also {
                it.request(
                    body = body(system, history, tool),
                    geminiRelayCacheEnabled = false,
                    sessionHeaderCount = 0,
                    sessionHeaderMatchesSessionId = false,
                    expectedSessionId = null,
                )
            }
        val first = request("Normal", "private-system", """{"role":"user","content":"private-history"}""")
        val normalId = logs.first().substringAfter("request=").substringBefore(' ')
        first.usage(Json.parseToJsonElement("""{"prompt_tokens":50000,"prompt_tokens_details":{"cached_tokens":0},"prompt_cache_hit_tokens":0,"prompt_cache_miss_tokens":50000}""").jsonObject)
        assertTrue(logs.last().contains("request=$normalId"))
        assertTrue(logs.last().contains("cached=0 deepseekHit=0 deepseekMiss=50000"))
        request("Heartbeat", "private-heartbeat-system", """{"role":"user","content":"private-history"},{"role":"user","content":"private-trigger"}""", "screen")
        val afterHeartbeat = request("Normal", "private-system", """{"role":"user","content":"private-history"},{"role":"assistant","content":"private-heartbeat-reply"},{"role":"user","content":"private-user-reply"}""")
        assertTrue(logs.any { it.contains("source=Normal") && it.contains("heartbeatRequestsSinceNormal=1") })
        val comparison = logs.last { it.contains("compare=previousNormal") }
        assertTrue(comparison.contains("baseline=$normalId baselineSource=Normal"))
        assertTrue(comparison.contains("sameSystem=true sameTools=true optionDiff=none"))
        assertTrue(comparison.contains("historySharedItems=1 previousHistoryItems=1 historyFirstDiff=items[1].appended"))
        afterHeartbeat.usage(Json.parseToJsonElement("""{"prompt_tokens":50001}""").jsonObject)
        assertTrue(logs.last().contains("cached=missing deepseekHit=missing deepseekMiss=missing"))
        assertFalse(logs.joinToString().contains("private-"))
        request("Normal", "private-system", """{"role":"user","content":"changed-history"}""")
        assertTrue(logs.last().contains("historyFirstDiff=items[0].content"))
        assertTrue(logs.takeLast(3).any { it.contains("heartbeatRequestsSinceNormal=0") })
    }

    @Test
    fun `wire fields distinguish tools options and moved runtime instructions`() {
        val logs = mutableListOf<String>()
        val diagnostics = RequestContextDiagnostics { _, message -> logs.add(message) }
        fun request(body: String) = diagnostics.begin("conversation", "Normal", "ChatCompletions", "provider")
            .request(
                body = Json.parseToJsonElement(body).jsonObject,
                geminiRelayCacheEnabled = false,
                sessionHeaderCount = 0,
                sessionHeaderMatchesSessionId = false,
                expectedSessionId = null,
            )
        request("""{"model":"deepseek-v4-pro","tools":[{"name":"time"},{"name":"weather"}],"messages":[{"role":"user","content":"hello"},{"role":"system","content":"state=INACTIVE"}],"stream":false}""")
        request("""{"model":"deepseek-v4-pro","tools":[{"name":"time"},{"name":"weather"}],"messages":[{"role":"user","content":"hello"},{"role":"assistant","content":"reply"},{"role":"system","content":"state=INACTIVE"}],"stream":true,"stream_options":{"include_usage":true}}""")
        assertTrue(logs.last().contains("sameSystem=true sameTools=true optionDiff=none"))
        assertTrue(logs.last().contains("wireSharedItems=1 previousItems=2 wireFirstDiff=items[1].role"))
        assertTrue(logs.last().contains("historySharedItems=1 previousHistoryItems=1"))
        request("""{"model":"different-model","tools":[{"name":"weather"},{"name":"time"}],"messages":[{"role":"user","content":"hello"}]}""")
        assertTrue(logs.last().contains("sameTools=false optionDiff=model"))
        diagnostics.begin("another-conversation", "Normal", "ChatCompletions", "provider")
            .request(
                body = body("system", """{"role":"user","content":"hello"}""", "time"),
                geminiRelayCacheEnabled = false,
                sessionHeaderCount = 0,
                sessionHeaderMatchesSessionId = false,
                expectedSessionId = null,
            )
        assertTrue(logs.last().contains("compare=previousNormal baseline=missing"))
    }

    @Test
    fun `voice call diagnostics inspect runtime instructions in last user message and trailing system`() {
        val logs = mutableListOf<String>()
        val diagnostics = RequestContextDiagnostics { tag, message -> logs.add("$tag $message") }

        val userPlacedBody = Json.parseToJsonElement(
            """{
                "model":"deepseek-v4-pro",
                "messages":[
                    {"role":"system","content":"stable system"},
                    {"role":"user","content":"earlier"},
                    {"role":"assistant","content":"earlier reply"},
                    {"role":"user","content":[
                        {"type":"text","text":"hello"},
                        {"type":"text","text":"[VOICE_CALL_RUNTIME_STATE]\nstate=ACTIVE\nSpeak in the first person and output only words you would actually say.\n[VOICE_CALL_RUNTIME_EVENT]\nconnected"}
                    ]}
                ]
            }"""
        ).jsonObject
        diagnostics.begin("conversation", "VoiceCall", "ChatCompletions", "provider")
            .request(
                body = userPlacedBody,
                geminiRelayCacheEnabled = false,
                sessionHeaderCount = 0,
                sessionHeaderMatchesSessionId = false,
                expectedSessionId = null,
            )

        val userPlacedLog = logs.first { it.startsWith("VoiceCallRequest ") }
        assertTrue(userPlacedLog.contains("runtimeStates=ACTIVE@user[3]"))
        assertTrue(userPlacedLog.contains("runtimeInLastUser=true"))
        assertTrue(userPlacedLog.contains("runtimeAfterLastUser=false"))
        assertTrue(userPlacedLog.contains("firstPerson=true"))
        assertTrue(userPlacedLog.contains("spokenOnly=true"))
        assertTrue(userPlacedLog.contains("connectionEvent=true"))

        logs.clear()
        val trailingSystemBody = Json.parseToJsonElement(
            """{
                "model":"deepseek-v4-pro",
                "messages":[
                    {"role":"system","content":"stable system"},
                    {"role":"user","content":"hello"},
                    {"role":"system","content":"[VOICE_CALL_RUNTIME_STATE]\nstate=ENDED"}
                ]
            }"""
        ).jsonObject
        diagnostics.begin("conversation", "VoiceCall", "ChatCompletions", "provider")
            .request(
                body = trailingSystemBody,
                geminiRelayCacheEnabled = false,
                sessionHeaderCount = 0,
                sessionHeaderMatchesSessionId = false,
                expectedSessionId = null,
            )

        val trailingSystemLog = logs.first { it.startsWith("VoiceCallRequest ") }
        assertTrue(trailingSystemLog.contains("runtimeStates=ENDED@system[2]"))
        assertTrue(trailingSystemLog.contains("runtimeInLastUser=false"))
        assertTrue(trailingSystemLog.contains("runtimeAfterLastUser=true"))
    }

    private fun body(system: String, history: String, tool: String) = Json.parseToJsonElement(
        """{"model":"deepseek-v4-pro","messages":[{"role":"system","content":"$system"},$history],"tools":[{"type":"function","function":{"name":"$tool","parameters":{}}}]}"""
    ).jsonObject
}
