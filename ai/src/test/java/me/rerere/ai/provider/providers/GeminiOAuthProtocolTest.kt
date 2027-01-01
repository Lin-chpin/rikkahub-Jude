package me.rerere.ai.provider.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiOAuthProtocolTest {
    @Test
    fun `native request writes prepared thumbnail bytes without persisting them`() {
        val original = UIMessagePart.Image(
            url = "file:///missing-original.jpg",
            metadata = buildJsonObject { put("thoughtSignature", "signed") },
        )
        val preview = original.copy(historicalThumbnailBase64 = "YWJj")
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(preview))
        val request = GoogleProvider(OkHttpClient()).buildCompletionRequestBody(
            listOf(message),
            TextGenerationParams(Model(modelId = "gemini-test")),
        )

        val contents = request.getValue("contents").jsonArray
        assertEquals(listOf("user", "model"), contents.map { it.jsonObject.getValue("role").jsonPrimitive.content })
        val part = contents.last().jsonObject.getValue("parts").jsonArray.single().jsonObject
        assertEquals("YWJj", part.getValue("inlineData").jsonObject.getValue("data").jsonPrimitive.content)
        assertEquals("image/jpeg", part.getValue("inlineData").jsonObject.getValue("mimeType").jsonPrimitive.content)
        assertEquals("signed", part.getValue("thoughtSignature").jsonPrimitive.content)
        assertFalse(json.encodeToString(UIMessage.serializer(), message).contains("YWJj"))
    }

    @Test
    fun `session id is stable for the same account conversation and uses Antigravity format`() {
        val first = deriveAntigravitySessionId("project-a", "conversation-a")
        val second = deriveAntigravitySessionId("project-a", "conversation-a")

        assertEquals(first, second)
        assertTrue(first.orEmpty().matches(Regex("-[0-9]+")))
    }

    @Test
    fun `session id differs across account projects and conversations`() {
        val original = deriveAntigravitySessionId("project-a", "conversation-a")

        assertNotEquals(original, deriveAntigravitySessionId("project-b", "conversation-a"))
        assertNotEquals(original, deriveAntigravitySessionId("project-a", "conversation-b"))
    }

    @Test
    fun `session id is added inside the native request and omitted without a conversation`() {
        val request = buildJsonObject { put("temperature", 0.2) }
        val withSession = request.withAntigravitySessionId("project-a", "conversation-a")
        val withoutSession = request.withAntigravitySessionId("project-a", null)

        assertTrue(withSession.getValue("sessionId").toString().matches(Regex("\"-[0-9]+\"")))
        assertNotSame(request, withSession)
        assertEquals(request, withoutSession)
    }
}
