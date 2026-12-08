package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.OpenAICodexCredentials
import me.rerere.ai.provider.OPENAI_CODEX_BASE_URL
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.OpenAIProvider
import me.rerere.ai.ui.ImageAspectRatio
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAIProviderModelsTest {
    @Test
    fun `subscription lists standalone GPT Image 2 and generates a batch directly`() = runBlocking {
        val setting = ProviderSetting.OpenAI(
            baseUrl = "$OPENAI_CODEX_BASE_URL/",
            authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
            codexCredentials = OpenAICodexCredentials("test-token", "test-refresh", "test-account"),
        )
        val sizes = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("Bearer test-token", request.header("Authorization"))
            assertEquals("test-account", request.header("ChatGPT-Account-Id"))
            val body = when (request.url.encodedPath) {
                "/backend-api/codex/models" -> """{"models":[{"slug":"gpt-6.2-sol"},{"slug":"gpt-image-2"}]}"""
                "/backend-api/codex/images/generations" -> {
                    assertEquals("POST", request.method)
                    assertTrue(!request.header("x-codex-image-turn-id").isNullOrBlank())
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    val imageRequest = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
                    assertEquals("gpt-image-2", imageRequest["model"]?.jsonPrimitive?.content)
                    assertEquals("2", imageRequest["n"]?.jsonPrimitive?.content)
                    sizes.add(imageRequest.getValue("size").jsonPrimitive.content)
                    """{"data":[{"b64_json":"aGVsbG8="},{"b64_json":"d29ybGQ="}]}"""
                }
                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        try {
            val provider = OpenAIProvider(client)
            val model = provider.listModels(setting).single { it.modelId == "gpt-image-2" }
            assertEquals(ModelType.IMAGE, model.type)
            assertEquals("GPT Image 2", model.displayName)
            for (ratio in listOf(ImageAspectRatio.SQUARE, ImageAspectRatio.LANDSCAPE, ImageAspectRatio.PORTRAIT)) {
                val result = provider.generateImage(setting, ImageGenerationParams(model, "A red fox", 2, ratio))
                assertEquals(listOf("aGVsbG8=", "d29ybGQ="), result.items.map { it.data })
            }
            assertEquals(listOf("1024x1024", "1536x864", "864x1536"), sizes)
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `Codex model URL includes client version`() {
        val setting = ProviderSetting.OpenAI(
            authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
            baseUrl = OPENAI_CODEX_BASE_URL,
        )

        val url = openAIModelsUrl(setting)

        assertEquals("$OPENAI_CODEX_BASE_URL/models", url.toString().substringBefore('?'))
        assertEquals("0.166.0", url.queryParameter("client_version"))
    }

    @Test
    fun `API key model URL has no Codex query parameter`() {
        val setting = ProviderSetting.OpenAI(
            authType = OpenAIAuthType.API_KEY,
            baseUrl = "https://api.openai.com/v1",
        )

        val url = openAIModelsUrl(setting)

        assertEquals("https://api.openai.com/v1/models", url.toString())
        assertNull(url.queryParameter("client_version"))
    }

    @Test
    fun `Codex model response filters hidden and unsupported models`() {
        val models = parseOpenAIModels(
            """
            {"models":[
              {"slug":"gpt-5.6-sol","display_name":"GPT-5.6 Sol","supported_in_api":true,"visibility":"list"},
              {"slug":"hidden","visibility":"hide"},
              {"slug":"unsupported","supported_in_api":false}
            ]}
            """.trimIndent()
        )

        assertEquals(1, models.size)
        assertEquals("gpt-5.6-sol", models.single().modelId)
        assertEquals("GPT-5.6 Sol", models.single().displayName)
    }

    @Test
    fun `Codex directory grants image generation only to the standalone model`() {
        val models = parseOpenAIModels(
            """{"models":[{"slug":"gpt-6.2-astra"},{"slug":"gpt-image-2"}]}""",
            authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
        )

        assertEquals(listOf(ModelType.CHAT, ModelType.IMAGE), models.map { it.type })
        assertTrue(models.first().tools.isEmpty())
        assertEquals("gpt-image-2", models.last().modelId)
    }
}
