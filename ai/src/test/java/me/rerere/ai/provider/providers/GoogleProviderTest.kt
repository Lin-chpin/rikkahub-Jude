package me.rerere.ai.provider.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GoogleProviderTest {
    private val provider = GoogleProvider(OkHttpClient())
    private val params = TextGenerationParams(Model(modelId = "gemini-3-flash"))
    private val tool = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool(
            toolCallId = "id", toolName = "generate_image", input = "{}",
            output = listOf(UIMessagePart.Text("done")),
            metadata = buildJsonObject {
                put("thoughtSignature", "signature")
                put("google_function_call_id", "native-id")
            },
        )),
    )

    @Test
    fun customContentsDoNotRetainAnOrphanFunctionResponse() {
        val override = Json.parseToJsonElement("""[
            {"role":"model","parts":[{"text":"orphan"}]},
            {"role":"user","parts":[{"functionResponse":{"name":"old"}}]},
            {"role":"user","parts":[{"text":"question"}]}
        ]""")
        val custom = params.copy(customBody = listOf(CustomBody(key = "contents", value = override)))
        val contents = provider.buildCompletionRequestBody(emptyList(), custom).getValue("contents").jsonArray
        assertEquals(override.jsonArray.last(), contents.single())
    }

    @Test
    fun rejectsMismatchedCustomFunctionResponsesBeforeSending() {
        val override = Json.parseToJsonElement("""[
            {"role":"user","parts":[{"text":"hello"}]},
            {"role":"model","parts":[{"functionCall":{"name":"search","id":"a"}}]},
            {"role":"user","parts":[{"functionResponse":{"name":"search","id":"b"}}]}
        ]""")
        val custom = params.copy(customBody = listOf(CustomBody(key = "contents", value = override)))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            provider.buildCompletionRequestBody(emptyList(), custom)
        }
    }

    @Test
    fun dropsAnOrphanToolPairAndStartsWithTheFirstRealUser() {
        val history = listOf(UIMessage.assistant("orphan"), tool, UIMessage.user("question"), UIMessage.user("details"))
        val contents = provider.buildCompletionRequestBody(history, params).getValue("contents").jsonArray
        val first = contents.single().jsonObject
        assertEquals("user", first.getValue("role").jsonPrimitive.content)
        assertEquals(listOf("question", "details"), first.getValue("parts").jsonArray.map {
            it.jsonObject.getValue("text").jsonPrimitive.content
        })
        assertFalse(contents.toString().contains("functionResponse"))
    }

    @Test
    fun assistantOnlyContinuationKeepsBothSidesOfSignedCallAfterUserBoundary() {
        val history = listOf(UIMessage.assistant("start"), tool)
        val contents = provider.buildCompletionRequestBody(history, params).getValue("contents").jsonArray
        assertEquals(listOf("user", "model", "user"), contents.map { it.jsonObject.getValue("role").jsonPrimitive.content })
        val call = contents[1].jsonObject.getValue("parts").jsonArray.last().jsonObject
        val result = contents[2].jsonObject.getValue("parts").jsonArray.single().jsonObject
        assertEquals("signature", call.getValue("thoughtSignature").jsonPrimitive.content)
        assertEquals("native-id", call.getValue("functionCall").jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals("native-id", result.getValue("functionResponse").jsonObject.getValue("id").jsonPrimitive.content)
    }
}
