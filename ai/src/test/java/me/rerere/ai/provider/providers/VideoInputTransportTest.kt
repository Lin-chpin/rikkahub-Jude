package me.rerere.ai.provider.providers

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.guessVideoMimeType
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoInputTransportTest {
    private val sampleVideoDataUrl = "data:video/webm;base64,AAAA"

    @Test
    fun `guessVideoMimeType detects extensions and falls back to container headers`() {
        assertEquals("video/mp4", guessVideoMimeType("clip.mp4"))
        assertEquals("video/webm", guessVideoMimeType("clip.WEBM"))
        assertEquals("video/quicktime", guessVideoMimeType("clip.mov"))
        assertEquals("video/x-matroska", guessVideoMimeType("clip.mkv"))
        assertEquals("video/3gpp", guessVideoMimeType("clip.3gp"))
        assertEquals("video/x-msvideo", guessVideoMimeType("clip.avi"))
        assertEquals("video/x-m4v", guessVideoMimeType("clip.m4v"))

        val ftypMp4 = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
        val ftypMov = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'q'.code.toByte(), 't'.code.toByte(), ' '.code.toByte(), ' '.code.toByte())
        val ebmlWebm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "webm".toByteArray(Charsets.ISO_8859_1)
        val ebmlMkv = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + "matroska".toByteArray(Charsets.ISO_8859_1)

        assertEquals("video/mp4", guessVideoMimeType("unknown", ftypMp4))
        assertEquals("video/quicktime", guessVideoMimeType("unknown", ftypMov))
        assertEquals("video/webm", guessVideoMimeType("unknown", ebmlWebm))
        assertEquals("video/x-matroska", guessVideoMimeType("unknown", ebmlMkv))
        assertEquals("video/mp4", guessVideoMimeType("unknown", null))
    }

    @Test
    fun `GoogleProvider serializes video with detected mimeType and raw base64`() {
        val provider = GoogleProvider(OkHttpClient())
        val body = provider.buildCompletionRequestBody(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Video(sampleVideoDataUrl)),
                ),
            ),
            params = TextGenerationParams(Model(modelId = "gemini-2.5-flash")),
        )

        val part = body.getValue("contents").jsonArray.single().jsonObject
            .getValue("parts").jsonArray.single().jsonObject
        val inlineData = part.getValue("inlineData").jsonObject
        assertEquals("video/webm", inlineData.getValue("mimeType").jsonPrimitive.content)
        assertEquals("AAAA", inlineData.getValue("data").jsonPrimitive.content)
    }

    @Test
    fun `ChatCompletionsAPI serializes video-only and text+video messages as video_url`() {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val provider = ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1")
        val params = TextGenerationParams(Model(modelId = "gpt-4o-omni"))

        val videoOnlyBody = api.buildChatCompletionRequest(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Video(sampleVideoDataUrl)),
                ),
            ),
            params = params,
            providerSetting = provider,
        )
        val videoOnlyPart = videoOnlyBody.getValue("messages").jsonArray.single().jsonObject
            .getValue("content").jsonArray.single().jsonObject
        assertEquals("video_url", videoOnlyPart.getValue("type").jsonPrimitive.content)
        assertEquals(
            sampleVideoDataUrl,
            videoOnlyPart.getValue("video_url").jsonObject.getValue("url").jsonPrimitive.content,
        )

        val mixedBody = api.buildChatCompletionRequest(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Text("What is in this video?"),
                        UIMessagePart.Video(sampleVideoDataUrl),
                    ),
                ),
            ),
            params = params,
            providerSetting = provider,
        )
        val mixedParts = mixedBody.getValue("messages").jsonArray.single().jsonObject
            .getValue("content").jsonArray
        assertEquals(2, mixedParts.size)
        assertEquals("text", mixedParts[0].jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("video_url", mixedParts[1].jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test
    fun `ResponseAPI serializes video-only and text+video messages as input_video`() {
        val api = ResponseAPI(OkHttpClient(), KeyRoulette.default())
        val provider = ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1")
        val params = TextGenerationParams(Model(modelId = "gpt-4o-omni"))

        val videoOnlyBody = api.buildRequestBody(
            providerSetting = provider,
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Video(sampleVideoDataUrl)),
                ),
            ),
            params = params,
            stream = false,
        )
        val videoOnlyPart = videoOnlyBody.getValue("input").jsonArray.single().jsonObject
            .getValue("content").jsonArray.single().jsonObject
        assertEquals("input_video", videoOnlyPart.getValue("type").jsonPrimitive.content)
        assertEquals(sampleVideoDataUrl, videoOnlyPart.getValue("video_url").jsonPrimitive.content)

        val mixedBody = api.buildRequestBody(
            providerSetting = provider,
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Text("Describe this clip"),
                        UIMessagePart.Video(sampleVideoDataUrl),
                    ),
                ),
            ),
            params = params,
            stream = false,
        )
        val mixedParts = mixedBody.getValue("input").jsonArray.single().jsonObject
            .getValue("content").jsonArray
        assertEquals(2, mixedParts.size)
        assertEquals("input_text", mixedParts[0].jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("input_video", mixedParts[1].jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test
    fun `ClaudeProvider throws clear error when user message contains video`() {
        val provider = ClaudeProvider(OkHttpClient())
        val thrown = runCatching {
            provider.buildMessageRequest(
                providerSetting = ProviderSetting.Claude(),
                messages = listOf(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(UIMessagePart.Video(sampleVideoDataUrl)),
                    ),
                ),
                params = TextGenerationParams(Model(modelId = "claude-sonnet-4")),
            )
        }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertTrue(thrown?.message.orEmpty().contains("Claude"))
        assertTrue(thrown?.message.orEmpty().contains("视频"))
    }
}
