package me.rerere.ai.provider.providers

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.OPENAI_CODEX_BASE_URL
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.OpenAICodexCredentials
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OpenAIImageReferenceRequestTest {
    @Test
    fun codexIdentityReferenceUsesEditsEndpointWithHighFidelityForImage15() = runBlocking {
        val (path, body) = captureCodexImageEdit("gpt-image-1.5")
        val requestJson = json.parseToJsonElement(body).jsonObject

        assertTrue(path.endsWith("/images/edits"))
        assertEquals("high", requestJson["input_fidelity"]?.jsonPrimitive?.contentOrNull)
        assertTrue(requestJson["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty().contains("preserve Mira's exact facial features"))
        assertEquals(1, requestJson["images"]?.jsonArray?.size)
        assertTrue(requestJson["images"]!!.jsonArray.single().jsonObject["image_url"]!!.jsonPrimitive.contentOrNull.orEmpty().startsWith("data:image/png;base64,"))
    }

    @Test
    fun codexIdentityReferenceUsesHighFidelityForImage1() = runBlocking {
        val (_, body) = captureCodexImageEdit("gpt-image-1")
        val requestJson = json.parseToJsonElement(body).jsonObject

        assertEquals("high", requestJson["input_fidelity"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun codexIdentityReferenceOmitsHighFidelityForImage1Mini() = runBlocking {
        val (_, body) = captureCodexImageEdit("gpt-image-1-mini")
        val requestJson = json.parseToJsonElement(body).jsonObject

        assertFalse(requestJson.containsKey("input_fidelity"))
    }

    @Test
    fun codexIdentityReferenceUsesEditsEndpointAndOmitsFidelityForImage2() = runBlocking {
        val (path, body) = captureCodexImageEdit("gpt-image-2")
        val requestJson = json.parseToJsonElement(body).jsonObject

        assertTrue(path.endsWith("/images/edits"))
        assertFalse(requestJson.containsKey("input_fidelity"))
        assertTrue(requestJson["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty().contains("preserve Mira's exact facial features"))
    }

    private suspend fun captureCodexImageEdit(modelId: String): Pair<String, String> {
        val image = Files.createTempFile("rikkahub-reference-", ".png").toFile()
        try {
            image.writeBytes(byteArrayOf(1, 2, 3))
            var path = ""
            var body = ""
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                path = request.url.encodedPath
                body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"data":[{"b64_json":"aGVsbG8="}]}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
            val provider = OpenAIProvider(client)
            val setting = ProviderSetting.OpenAI(
                baseUrl = OPENAI_CODEX_BASE_URL,
                authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
                codexCredentials = OpenAICodexCredentials("access-token", "refresh-token", "account-id"),
            )
            val model = Model(modelId = modelId, type = ModelType.IMAGE)

            provider.generateImage(
                setting,
                ImageGenerationParams(
                    model = model,
                    prompt = "Strictly preserve Mira's exact facial features, hairstyle, and identity from Reference image 1.\n\nA garden portrait",
                    aspectRatio = ImageAspectRatio.PORTRAIT,
                    referenceImages = listOf(image.absolutePath),
                ),
            )

            return path to body
        } finally {
            image.delete()
        }
    }
}
