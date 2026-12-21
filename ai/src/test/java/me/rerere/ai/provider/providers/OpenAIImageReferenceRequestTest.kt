package me.rerere.ai.provider.providers

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.ImageEditParams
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
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class OpenAIImageReferenceRequestTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val dashScope = "https://dashscope.aliyuncs.com/compatible-mode/v1"
    private val workspace = "https://ws-test.cn-beijing.maas.aliyuncs.com/compatible-mode/v1"

    @Test
    fun bailianSingleReferenceUsesJsonGenerationWithManagedIdentityAndCustomSize() = runBlocking {
        val image = temporary.newFile("face.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val request = captureApiRequest(
            dashScope, "qwen-image-3.0", listOf(image.absolutePath),
            customBody = listOf(
                CustomBody("size", JsonPrimitive("1280x960")),
                CustomBody("prompt", JsonPrimitive("replacement")),
                CustomBody("image", JsonPrimitive("replacement")),
                CustomBody("images", JsonPrimitive("replacement")),
            ),
        )
        assertEquals("/compatible-mode/v1/images/generations", request.url.encodedPath)
        assertEquals("application/json", request.body!!.contentType().toString().substringBefore(';'))
        assertTrue(request.body!!.isOneShot())
        val body = request.jsonBody()
        assertEquals("qwen-image-3.0", body["model"]!!.jsonPrimitive.content)
        assertEquals("A garden portrait", body["prompt"]!!.jsonPrimitive.content)
        assertEquals("1280x960", body["size"]!!.jsonPrimitive.content)
        assertEquals("data:image/png;base64,AQID", body["image"]!!.jsonPrimitive.content)
        assertFalse("images" in body)
    }

    @Test
    fun manuallySelectedBailianImageAlsoUsesJsonGeneration() = runBlocking {
        val image = temporary.newFile("chosen.png").apply { writeBytes(byteArrayOf(1)) }
        val request = captureApiRequest(workspace, "qwen-image-2.1-pro", listOf(image.absolutePath), edit = true)
        assertEquals("/compatible-mode/v1/images/generations", request.url.encodedPath)
        assertEquals("data:image/png;base64,AQ==", request.jsonBody()["image"]!!.jsonPrimitive.content)
    }

    @Test
    fun bailianReferenceArraysPreserveOrderThroughEachModelsLimit() = runBlocking {
        val first = temporary.newFile("first.jpg").apply { writeBytes(byteArrayOf(1)) }
        val second = temporary.newFile("second.png").apply { writeBytes(byteArrayOf(2)) }
        for ((model, count) in listOf(
            "qwen-image-3.0" to 3, "qwen-image-3.0-pro" to 3,
            "qwen-image-2.1-pro" to 10, "qwen-image-2.1-turbo" to 10,
        )) {
            val paths = List(count) { if (it == 0) first.absolutePath else second.absolutePath }
            val request = captureApiRequest("$workspace/", model, paths)
            assertEquals("/compatible-mode/v1/images/generations", request.url.encodedPath)
            val images = request.jsonBody()["image"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(listOf("data:image/jpeg;base64,AQ==") + List(count - 1) { "data:image/png;base64,Ag==" }, images)
        }
    }

    @Test
    fun bailianRejectsTooManyReferencesBeforeSending() = runBlocking {
        val image = temporary.newFile("ref.png").apply { writeBytes(byteArrayOf(1)) }
        for ((model, count) in listOf("qwen-image-3.0-pro" to 4, "qwen-image-2.1-turbo" to 11)) {
            var sent = false
            val failure = runCatching {
                captureApiRequest(dashScope, model, List(count) { image.absolutePath }) { sent = true }
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertFalse(sent)
        }
    }

    @Test
    fun bailianRejectsOversizedImageBeforeSending() = runBlocking {
        val image = temporary.newFile("oversized.png")
        java.io.RandomAccessFile(image, "rw").use { it.setLength(10L * 1024 * 1024 + 1) }
        var sent = false
        val failure = runCatching {
            captureApiRequest(dashScope, "qwen-image-3.0", listOf(image.absolutePath)) { sent = true }
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertFalse(sent)
    }

    @Test
    fun textOnlyBailianAndThirdPartyEditsKeepExistingProtocols() = runBlocking {
        val plain = captureApiRequest(dashScope, "qwen-image-3.0", emptyList())
        assertEquals("/compatible-mode/v1/images/generations", plain.url.encodedPath)
        assertFalse("image" in plain.jsonBody())
        val image = temporary.newFile("ref.png").apply { writeBytes(byteArrayOf(1)) }
        for ((baseUrl, model) in listOf(
            "https://relay.example/v1" to "qwen-image-3.0",
            "https://dashscope.aliyuncs.com.relay.example/compatible-mode/v1" to "qwen-image-3.0",
            "https://ws-test.cn-beijing.maas.aliyuncs.com.relay.example/compatible-mode/v1" to "qwen-image-2.1-pro",
            dashScope to "gpt-image-2",
            dashScope to "qwen-image-3.0-custom",
        )) {
            val request = captureApiRequest(baseUrl, model, listOf(image.absolutePath))
            assertTrue(request.url.encodedPath.endsWith("/images/edits"))
            assertEquals("multipart", request.body!!.contentType()!!.type)
        }
    }

    private fun Request.jsonBody() =
        json.parseToJsonElement(Buffer().also { body!!.writeTo(it) }.readUtf8()).jsonObject

    private suspend fun captureApiRequest(
        baseUrl: String,
        modelId: String,
        paths: List<String>,
        customBody: List<CustomBody> = emptyList(),
        edit: Boolean = false,
        onRequest: () -> Unit = {},
    ): Request {
        lateinit var captured: Request
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            captured = chain.request()
            onRequest()
            Response.Builder()
                .request(captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"data":[{"b64_json":"aGVsbG8="}]}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val provider = OpenAIProvider(client)
        val setting = ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "key")
        val model = Model(modelId = modelId, type = ModelType.IMAGE)
        if (edit) {
            provider.editImage(setting, ImageEditParams(model, "A garden portrait", paths, customBody = customBody))
        } else {
            provider.generateImage(
                setting,
                ImageGenerationParams(
                    model = model,
                    prompt = "A garden portrait",
                    referenceImages = paths,
                    customBody = customBody,
                ),
            )
        }
        return captured
    }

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
