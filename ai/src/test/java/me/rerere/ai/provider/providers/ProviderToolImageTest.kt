package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderToolImageTest {
    private val client = OkHttpClient()
    private val params = TextGenerationParams(
        Model(modelId = "gemini-3-flash", inputModalities = listOf(Modality.TEXT, Modality.IMAGE)),
        suppressContentLogs = true,
    )
    private val data = "data:image/png;base64,QUJD"
    private val frame = UIMessagePart.Tool(
        toolCallId = "a", toolName = "mcp__frame", input = "{}",
        output = listOf(UIMessagePart.Text("caption"), UIMessagePart.Image(data)),
        metadata = buildJsonObject { put("thoughtSignature", "signed") },
    )
    private val timing = UIMessagePart.Tool(
        toolCallId = "b", toolName = "mcp__time", input = "{}",
        output = listOf(UIMessagePart.Text("one"), UIMessagePart.Text("two")),
    )
    private val assistant = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(frame, timing))
    private val messages = listOf(UIMessage.user("watch"), assistant)

    @Test
    fun historicalThumbnailIsSentInsteadOfOriginalAcrossProviders() {
        val thumbnail = UIMessagePart.Image(data, historicalThumbnailBase64 = "REVG")
        val history = listOf(UIMessage(role = MessageRole.USER, parts = listOf(thumbnail, UIMessagePart.Image(data))))
        val expected = listOf("data:image/jpeg;base64,REVG", data)
        val responses = ResponseAPI(client).buildMessages(history).single().jsonObject.getValue("content").jsonArray
        assertEquals(expected, responses.map { it.jsonObject.getValue("image_url").jsonPrimitive.content })
        val chat = ChatCompletionsAPI(client, KeyRoulette.default()).buildChatCompletionRequest(
            history, params, ProviderSetting.OpenAI(apiKey = "test", baseUrl = "https://example.invalid/v1"),
        ).getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
        assertEquals(expected, chat.map { it.jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content })

        val google = GoogleProvider(client).buildCompletionRequestBody(history, params)
            .getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
            .map { it.jsonObject.getValue("inlineData").jsonObject }
        val claude = ClaudeProvider(client, null).buildMessageRequest(
            ProviderSetting.Claude(apiKey = "test", promptCaching = false), history, params,
        ).getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
            .map { it.jsonObject.getValue("source").jsonObject }
        for ((parts, mimeKey) in listOf(google to "mimeType", claude to "media_type")) {
            assertEquals(listOf("REVG", "QUJD"), parts.map { it.getValue("data").jsonPrimitive.content })
            assertEquals(listOf("image/jpeg", "image/png"), parts.map { it.getValue(mimeKey).jsonPrimitive.content })
        }
    }

    @Test
    fun responsesReplaysImageGenerationByIdWithoutUploadingTheFile() {
        val image = UIMessagePart.Image(
            "file:///expired.png", metadata = buildJsonObject { put("openai_image_call_id", "ig_1") },
        )
        val item = ResponseAPI(client).buildMessages(
            listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(image))),
        ).single().jsonObject
        assertEquals(buildJsonObject {
            put("type", "image_generation_call")
            put("id", "ig_1")
        }, item)
        val withoutId = image.copy(
            metadata = buildJsonObject { put("openai_image_call_id", JsonNull) },
            historicalThumbnailBase64 = "REVG",
        )
        val fallback = ResponseAPI(client).buildMessages(
            listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(withoutId))),
        ).single().jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals("data:image/jpeg;base64,REVG", fallback.getValue("image_url").jsonPrimitive.content)
    }

    @Test
    fun googleKeepsParallelFunctionResponsesTogetherBeforeInlineData() {
        val api = GoogleProvider(client)
        for (input in listOf(messages, listOf(assistant))) {
            val turns = api.buildCompletionRequestBody(input, params).getValue("contents").jsonArray
            assertEquals(listOf("user", "model", "user"), turns.map { it.jsonObject.getValue("role").jsonPrimitive.content })
            val parts = turns.last().jsonObject.getValue("parts").jsonArray
            assertEquals(3, parts.size)
            assertEquals(listOf("mcp__frame", "mcp__time"), parts.take(2).map {
                it.jsonObject.getValue("functionResponse").jsonObject.getValue("name").jsonPrimitive.content
            })
            val image = parts.last().jsonObject.getValue("inlineData").jsonObject
            assertEquals("image/png", image.getValue("mimeType").jsonPrimitive.content)
            assertEquals("QUJD", image.getValue("data").jsonPrimitive.content)
        }
    }

    @Test
    fun responsesOnlyUsesArraysForMixedOutput() {
        val output = ResponseAPI(client).buildMessages(messages)
            .map { it.jsonObject }.filter { "output" in it }
        assertEquals(listOf("a", "b"), output.map { it.getValue("call_id").jsonPrimitive.content })
        val blocks = output.first().getValue("output").jsonArray
        assertEquals(listOf("input_text", "input_image"), blocks.map { it.jsonObject.getValue("type").jsonPrimitive.content })
        assertEquals("caption", blocks.first().jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals(data, blocks.last().jsonObject.getValue("image_url").jsonPrimitive.content)
        assertEquals("one\ntwo", output.last().getValue("output").jsonPrimitive.content)
    }

    @Test
    fun chatUsesOneTemporaryUserMessageAfterAllToolResults() {
        val turns = ChatCompletionsAPI(client, KeyRoulette.default()).buildChatCompletionRequest(
            messages, params, ProviderSetting.OpenAI(apiKey = "test", baseUrl = "https://example.invalid/v1"),
        ).getValue("messages").jsonArray
        assertEquals(listOf("user", "assistant", "tool", "tool", "user"), turns.map {
            it.jsonObject.getValue("role").jsonPrimitive.content
        })
        assertEquals("caption", turns[2].jsonObject.getValue("content").jsonPrimitive.content)
        val image = turns.last().jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals(data, image.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content)
        assertEquals(2, messages.size)
    }

    @Test
    fun claudeKeepsImageInsideItsOwnToolResult() {
        val turns = ClaudeProvider(client, null).buildMessageRequest(
            ProviderSetting.Claude(apiKey = "test", promptCaching = false), messages, params,
        ).getValue("messages").jsonArray
        val results = turns.last().jsonObject.getValue("content").jsonArray
        assertEquals(2, results.size)
        val blocks = results.first().jsonObject.getValue("content").jsonArray
        assertTrue("text" in blocks.first().jsonObject)
        val source = blocks.last().jsonObject.getValue("source").jsonObject
        assertEquals("QUJD", source.getValue("data").jsonPrimitive.content)
    }
}
