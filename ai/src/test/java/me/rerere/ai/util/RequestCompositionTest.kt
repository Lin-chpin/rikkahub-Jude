package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class RequestCompositionTest {
    @Test
    fun countsOnlySerializedAudioBlocksAcrossProtocols() {
        val examples = listOf(
            "input" to """{"type":"input_audio","audio_url":"data:audio/wav;base64,AQ=="}""",
            "messages" to """{"type":"input_audio","input_audio":{"format":"wav","data":"AQ=="}}""",
            "contents" to """{"inlineData":{"mimeType":"audio/mp4","data":"AQ=="}}""",
            "contents" to """{"inline_data":{"mime_type":"audio/wav","data":"AQ=="}}""",
        )
        for ((key, block) in examples) {
            val parts = if (key == "contents") "parts" else "content"
            val body = parse("""{"$key":[{"role":"user","$parts":[$block,{"text":"[语音消息] hi"}]}]}""")
            val composition = body.requestComposition()
            assertEquals(bytes(parse(block)), composition.audioBytes)
            assertEquals(0L, composition.imageBytes)
            assertEquals(bytes(parse("""{"text":"[语音消息] hi"}""")), composition.historyTextBytes)
        }
    }

    @Test
    fun countsGeminiWireSectionsIncludingInlineImageAndFunctionResult() {
        val wire = parse(
            """
            {
              "project":"opaque",
              "request":{
                "systemInstruction":{"parts":[{"text":"规则"}]},
                "tools":[{"functionDeclarations":[{"name":"lookup"}]}],
                "contents":[
                  {"role":"user","parts":[{"text":"hello"},{"inlineData":{"mimeType":"image/png","data":"YWJj"}}]},
                  {"role":"model","parts":[{"functionCall":{"name":"lookup","args":{"id":"42"}}}]},
                  {"role":"user","parts":[{"functionResponse":{"name":"lookup","response":{"result":"data"}}}]}
                ]
              }
            }
            """,
        )
        val request = wire.getValue("request").jsonObject
        val messages = request.getValue("contents").jsonArray
        val userParts = messages.first().jsonObject.getValue("parts").jsonArray
        val result = messages.last().jsonObject.getValue("parts").jsonArray.single()
        assertEquals(
            RequestComposition(
                bytes(request.getValue("systemInstruction")),
                bytes(userParts[0]),
                bytes(userParts[1]),
                bytes(request.getValue("tools")),
                bytes(result),
            ),
            wire.requestComposition(),
        )
    }

    @Test
    fun countsMessagesToolOutputInItsOwnBucketAcrossProviderFormats() {
        val chat = parse(
            """
            {"messages":[{"role":"developer","content":"rules"},{"role":"user","content":"hello"},
              {"role":"tool","content":"search result"}]}
            """,
        )
        val responses = parse(
            """
            {"instructions":"rules","input":[{"role":"user","content":"hello"},
              {"type":"function_call_output","output":"search result"}]}
            """,
        )
        val claude = parse(
            """
            {"system":"rules","messages":[{"role":"user","content":"hello"},
              {"role":"user","content":[{"type":"tool_result","content":"search result"}]}]}
            """,
        )
        val toolBlocks = listOf(
            chat.getValue("messages").jsonArray.last(),
            responses.getValue("input").jsonArray.last(),
            claude.getValue("messages").jsonArray.last().jsonObject.getValue("content").jsonArray.single(),
        )
        listOf(chat, responses, claude).zip(toolBlocks).forEach { (request, toolBlock) ->
            assertEquals(
                RequestComposition(bytes(JsonPrimitive("rules")), bytes(JsonPrimitive("hello")), 0, 0, bytes(toolBlock)),
                request.requestComposition(),
            )
        }
    }

    @Test
    fun byteCountMatchesActualJsonWithUnicodeAndControlCharacters() {
        val value = JsonPrimitive("emoji 😀 中文 é \" \\ \n \b \u001f")
        assertEquals(bytes(value), value.jsonUtf8Size())
    }

    private fun parse(value: String) = Json.parseToJsonElement(value).jsonObject

    private fun bytes(value: kotlinx.serialization.json.JsonElement): Long =
        value.toString().encodeToByteArray().size.toLong()
}
