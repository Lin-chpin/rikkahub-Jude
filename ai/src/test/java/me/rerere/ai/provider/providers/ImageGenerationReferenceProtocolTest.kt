package me.rerere.ai.provider.providers

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ImageReferenceUnsupportedException
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.OPENAI_CODEX_BASE_URL
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.OpenAICodexCredentials
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.util.json
import me.rerere.common.http.RequestLogPrivacy
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageGenerationReferenceProtocolTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `OpenAI routes references to ordered multipart edits and omits fidelity for GPT Image 2`() = runBlocking {
        val user = temp.newFile("user.jpg").apply { writeText("user-ref") }
        val assistant = temp.newFile("assistant.webp").apply { writeText("assistant-ref") }
        val setting = ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1/", apiKey = "key")
        withClient({ request ->
            assertEquals("/v1/images/edits", request.url.encodedPath)
            assertEquals("Bearer key", request.header("Authorization"))
            assertNotNull(request.tag(RequestLogPrivacy::class.java))
            val body = request.bodyText()
            assertEquals(2, Regex("name=\"image\\[\\]\"").findAll(body).count())
            assertTrue(body.indexOf("user-ref") in 0 until body.indexOf("assistant-ref"))
            assertTrue(body.contains("Content-Type: image/jpeg"))
            assertTrue(body.contains("Content-Type: image/webp"))
            assertTrue(body.contains("gpt-image-2"))
            assertTrue(body.contains("1536x864"))
            assertTrue(body.contains("The user and assistant"))
            assertFalse(body.contains("input_fidelity"))
            assertFalse(body.contains("custom prompt"))
            response(request, """{"data":[{"b64_json":"aW1hZ2U="}]}""")
        }) { client ->
            val result = OpenAIProvider(client).generateImage(
                setting,
                ImageGenerationParams(
                    model = imageModel("gpt-image-2"),
                    prompt = "The user and assistant",
                    aspectRatio = ImageAspectRatio.LANDSCAPE,
                    referenceImages = listOf(user.absolutePath, assistant.absolutePath),
                    customBody = listOf(
                        CustomBody("input_fidelity", JsonPrimitive("high")),
                        CustomBody("prompt", JsonPrimitive("custom prompt")),
                    ),
                ),
            )
            assertEquals("aW1hZ2U=", result.items.single().data)
        }
    }

    @Test
    fun `Codex routes references to authenticated JSON edits`() = runBlocking {
        val user = temp.newFile("user.png").apply { writeText("user") }
        val assistant = temp.newFile("assistant.jpg").apply { writeText("assistant") }
        val setting = ProviderSetting.OpenAI(
            baseUrl = "$OPENAI_CODEX_BASE_URL/",
            authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
            codexCredentials = OpenAICodexCredentials("token", "refresh", "account"),
        )
        withClient({ request ->
            assertEquals("/backend-api/codex/images/edits", request.url.encodedPath)
            assertEquals("Bearer token", request.header("Authorization"))
            assertEquals("account", request.header("ChatGPT-Account-Id"))
            assertTrue(!request.header("x-codex-image-turn-id").isNullOrBlank())
            assertNotNull(request.tag(RequestLogPrivacy::class.java))
            val body = request.bodyJson()
            assertEquals(JsonPrimitive("gpt-image-2"), body["model"])
            assertEquals(JsonPrimitive("The user and assistant"), body["prompt"])
            assertEquals(JsonPrimitive("864x1536"), body["size"])
            assertEquals(JsonPrimitive(2), body["n"])
            assertFalse(body.containsKey("input_fidelity"))
            assertEquals(
                listOf("data:image/png;base64,dXNlcg==", "data:image/jpeg;base64,YXNzaXN0YW50"),
                body.getValue("images").jsonArray.map { it.jsonObject.getValue("image_url").jsonPrimitive.content },
            )
            response(request, """{"data":[{"b64_json":"aW1hZ2U="},{"b64_json":"dHdv"}]}""")
        }) { client ->
            val result = OpenAIProvider(client).generateImage(
                setting,
                ImageGenerationParams(
                    model = imageModel("gpt-image-2"),
                    prompt = "The user and assistant",
                    numOfImages = 2,
                    aspectRatio = ImageAspectRatio.PORTRAIT,
                    referenceImages = listOf(user.absolutePath, assistant.absolutePath),
                    customBody = listOf(CustomBody("input_fidelity", JsonPrimitive("high"))),
                ),
            )
            assertEquals(listOf("aW1hZ2U=", "dHdv"), result.items.map { it.data })
        }
    }

    @Test
    fun `OpenAI relay that rejects edits reports the reference incompatibility without falling back`() = runBlocking {
        val user = temp.newFile("user.png").apply { writeText("reference") }
        val paths = mutableListOf<String>()
        withClient({ request ->
            paths += request.url.encodedPath
            val body = request.bodyText()
            assertTrue(body.contains("""name="image";"""))
            assertTrue(body.contains("name=\"input_fidelity\"\r\n\r\nhigh"))
            response(request, """{"error":{"code":"not_found"}}""", code = 404)
        }) { client ->
            val failure = runCatching {
                OpenAIProvider(client).generateImage(
                    ProviderSetting.OpenAI(baseUrl = "https://relay.example/v1", apiKey = "key"),
                    ImageGenerationParams(imageModel("gpt-image-1.5"), "The user", referenceImages = listOf(user.absolutePath)),
                )
            }.exceptionOrNull()

            assertTrue(failure is ImageReferenceUnsupportedException)
            assertEquals(listOf("/v1/images/edits"), paths)
        }
    }

    @Test
    fun `Google API sends the ordered references as native image parts before the prompt`() = runBlocking {
        val params = geminiParams()
        var requests = 0
        withClient({ request ->
            requests++
            assertEquals("/v1beta/models/gemini-3-pro-image:generateContent", request.url.encodedPath)
            assertEquals("key", request.header("x-goog-api-key"))
            assertNotNull(request.tag(RequestLogPrivacy::class.java))
            assertNativeRequest(request.bodyJson())
            response(request, GEMINI_IMAGE_RESPONSE)
        }) { client ->
            val result = GoogleProvider(client).generateImage(
                ProviderSetting.Google(baseUrl = "https://generativelanguage.googleapis.com/v1beta", apiKey = "key"),
                params.copy(numOfImages = 2),
            )
            assertEquals(listOf("ZmluYWw=", "ZmluYWw="), result.items.map { it.data })
            assertEquals(2, requests)
        }
    }

    @Test
    fun `Gemini subscription keeps the native media and prompt inside its authenticated envelope`() = runBlocking {
        val params = geminiParams()
        val tokenProvider = object : GeminiOAuthTokenProvider {
            override suspend fun getCredentials() = GeminiOAuthCredentials("token", "my-project")
            override suspend fun markUnauthorized(accessToken: String) = Unit
        }
        withClient({ request ->
            assertEquals("/v1internal:generateContent", request.url.encodedPath)
            assertEquals("Bearer token", request.header("Authorization"))
            assertNotNull(request.tag(RequestLogPrivacy::class.java))
            val envelope = request.bodyJson()
            assertEquals(JsonPrimitive("image_gen"), envelope["requestType"])
            assertEquals(JsonPrimitive("my-project"), envelope["project"])
            assertNativeRequest(envelope.getValue("request").jsonObject)
            response(request, """{"response":$GEMINI_IMAGE_RESPONSE}""")
        }) { client ->
            val result = GoogleProvider(client, geminiOAuthTokenProvider = tokenProvider).generateImage(
                ProviderSetting.Google(authType = GoogleAuthType.GEMINI_SUBSCRIPTION),
                params,
            )
            assertEquals("ZmluYWw=", result.items.single().data)
        }
    }

    @Test
    fun `Imagen predict refuses reference images before making any network request`() = runBlocking {
        withClient({ error("Imagen request must not be sent with reference images") }) { client ->
            val failure = runCatching {
                GoogleProvider(client).generateImage(
                    ProviderSetting.Google(apiKey = "key"),
                    ImageGenerationParams(
                        imageModel("imagen-4.0-generate-001"),
                        "An image",
                        referenceImages = listOf("reference-file-is-not-read"),
                    ),
                )
            }.exceptionOrNull()
            assertTrue(failure is ImageReferenceUnsupportedException)
        }
    }

    private fun geminiParams(): ImageGenerationParams {
        val user = temp.newFile("user.jpg").apply { writeText("user") }
        val assistant = temp.newFile("assistant.webp").apply { writeText("assistant") }
        return ImageGenerationParams(
            model = imageModel("gemini-3-pro-image"),
            prompt = "The user and assistant",
            aspectRatio = ImageAspectRatio.PORTRAIT,
            referenceImages = listOf(user.absolutePath, assistant.absolutePath),
            customBody = listOf(CustomBody("contents", JsonArray(emptyList()))),
        )
    }

    private fun assertNativeRequest(body: JsonObject) {
        val parts = body.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
        val inline = parts.take(2).map { it.jsonObject.getValue("inlineData").jsonObject }
        assertEquals(listOf("image/jpeg", "image/webp"), inline.map { it.getValue("mimeType").jsonPrimitive.content })
        assertEquals(listOf("dXNlcg==", "YXNzaXN0YW50"), inline.map { it.getValue("data").jsonPrimitive.content })
        assertEquals(JsonPrimitive("The user and assistant"), parts.last().jsonObject["text"])
        assertEquals(3, parts.size)
        val config = body.getValue("generationConfig").jsonObject
        assertEquals(JsonPrimitive("IMAGE"), config.getValue("responseModalities").jsonArray.single())
        assertEquals(JsonPrimitive("9:16"), config.getValue("imageConfig").jsonObject["aspectRatio"])
    }

    private fun imageModel(id: String) = Model(modelId = id, type = ModelType.IMAGE)

    private fun Request.bodyText() = Buffer().also { requireNotNull(body).writeTo(it) }.readUtf8()

    private fun Request.bodyJson() = json.parseToJsonElement(bodyText()).jsonObject

    private fun response(request: Request, content: String, code: Int = 200) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("Test response").body(content.toResponseBody()).build()

    private suspend fun withClient(response: (Request) -> Response, run: suspend (OkHttpClient) -> Unit) {
        val client = OkHttpClient.Builder().addInterceptor { response(it.request()) }.build()
        try {
            run(client)
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    private companion object {
        const val GEMINI_IMAGE_RESPONSE = """{"candidates":[{"content":{"parts":[{"thought":true,"inlineData":{"data":"interim"}},{"inlineData":{"mimeType":"image/png","data":"ZmluYWw="}}]}}]}"""
    }
}
