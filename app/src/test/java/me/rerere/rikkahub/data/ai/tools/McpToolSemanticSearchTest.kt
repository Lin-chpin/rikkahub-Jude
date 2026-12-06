package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.OpenAIProvider
import me.rerere.common.http.RequestLogPrivacy
import me.rerere.rikkahub.data.datastore.McpToolSemanticConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpToolSemanticSearchTest {
    @get:Rule
    val cacheDirectory = TemporaryFolder()

    @Test
    fun resolvesConnectedEmbeddingWithItsOwnCredentialsAndAcceptsPreviouslyImportedKnownIds() {
        val model = Model(modelId = "BAAI/bge-m3")
        val provider = ProviderSetting.OpenAI(apiKey = "connected-key", models = listOf(model))
        val settings = Settings(
            providers = listOf(provider),
            mcpToolSemanticConfig = McpToolSemanticConfig(enabled = true, modelUuid = model.id),
        )

        val target = resolveMcpToolSemanticTarget(settings)

        assertEquals(model.id, target?.model?.id)
        assertEquals(ModelType.EMBEDDING, target?.model?.type)
        assertEquals(provider, target?.providerSetting)
    }

    @Test
    fun onlyUsesEnabledEmbeddingRoute() {
        val chat = Model(modelId = "chat")
        val embedding = Model(modelId = "custom-embedding", type = ModelType.EMBEDDING)
        val provider = ProviderSetting.OpenAI(models = listOf(chat, embedding))
        val settings = Settings(providers = listOf(provider))
        val enabled = McpToolSemanticConfig(enabled = true, modelUuid = embedding.id)

        assertNull(resolveMcpToolSemanticTarget(settings.copy(
            mcpToolSemanticConfig = enabled.copy(enabled = false, useSeparateApi = true, embeddingModelId = "BAAI/bge-m3"),
        )))
        assertNull(resolveMcpToolSemanticTarget(settings.copy(mcpToolSemanticConfig = enabled.copy(modelUuid = chat.id))))
        assertNull(resolveMcpToolSemanticTarget(settings.copy(mcpToolSemanticConfig = enabled.copy(modelUuid = null))))
        assertNull(resolveMcpToolSemanticTarget(settings.copy(
            providers = listOf(provider.copy(authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION)),
            mcpToolSemanticConfig = enabled,
        )))
        assertNull(resolveMcpToolSemanticTarget(settings.copy(
            providers = listOf(provider.copy(enabled = false)),
            mcpToolSemanticConfig = enabled,
        )))
        assertNull(resolveMcpToolSemanticTarget(settings.copy(mcpToolSemanticConfig = enabled.copy(useSeparateApi = true))))
    }

    @Test
    fun preservesOldApiSettingsWhileRequiringAnEmbeddingModel() {
        val config = JsonInstant.decodeFromString<McpToolSemanticConfig>(
            """{"enabled":true,"useSeparateApi":true,"apiKey":"mcp-key","baseUrl":"https://mcp.example/v1",
                "chatModelId":"old-chat","chatCompletionsPath":"/chat/completions","useResponseApi":true}""",
        )
        val settings = Settings(mcpToolSemanticConfig = config)
        assertNull(resolveMcpToolSemanticTarget(settings))

        val target = resolveMcpToolSemanticTarget(settings.copy(
            mcpToolSemanticConfig = config.copy(embeddingModelId = "text-embedding-v4"),
        ))
        assertEquals("text-embedding-v4", target?.model?.modelId)
        assertEquals("mcp-key", target?.providerSetting?.apiKey)
        assertEquals("https://mcp.example/v1", target?.providerSetting?.baseUrl)
        assertEquals("BAAI/bge-m3", config.copy(legacyModelId = "BAAI/bge-m3").selectedEmbeddingModelId())
    }

    @Test
    fun ranksCompleteCatalogUsingTheConfiguredEmbeddingEndpointAndResponseIndices() = runBlocking {
        val requests = mutableListOf<List<String>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/v1/embeddings", request.url.encodedPath)
            assertEquals("Bearer mcp-key", request.header("Authorization"))
            assertEquals(RequestLogPrivacy, request.tag(RequestLogPrivacy::class.java))
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            assertEquals("text-embedding-v4", body.getValue("model").jsonPrimitive.content)
            val input = when (val payload = body.getValue("input")) {
                is JsonArray -> payload.map { it.jsonPrimitive.content }
                else -> listOf(payload.jsonPrimitive.content)
            }
            requests.add(input)
            val rows = input.mapIndexed { index, value ->
                val vector = when {
                    value == "明天的天气" || value.startsWith("weather_tool") -> "[1,0]"
                    else -> "[-1,0]"
                }
                """{"index":${index},"embedding":${vector}}"""
            }.reversed().joinToString(",")
            Response.Builder()
                .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"data":[${rows}]}""".toResponseBody()).build()
        }.build()
        fun newSearch() = McpToolSemanticSearch(McpToolEmbeddingCache(cacheDirectory.root)) {
            OpenAIProvider(client)
        }
        val search = newSearch()
        val documents = (1..34).map { document("other_${it}") } + document("weather_tool")
        val settings = Settings(mcpToolSemanticConfig = McpToolSemanticConfig(
            enabled = true,
            useSeparateApi = true,
            embeddingModelId = "text-embedding-v4",
            apiKey = "mcp-key",
            baseUrl = "https://mcp.example/v1/",
        ))

        val matches = search.search("明天的天气", documents, 4, settings)

        assertEquals(listOf("weather_tool"), matches?.map { it.document.toolName })
        assertEquals(listOf(10, 10, 10, 6), requests.map { it.size })
        assertEquals("明天的天气", requests.first().first())
        assertTrue(requests.last().last().contains("Weather forecast"))
        assertTrue(requests.last().last().contains("city"))

        val reopened = newSearch()
        val cached = reopened.search("明天的天气", documents, 4, settings)
        assertEquals(listOf("weather_tool"), cached?.map { it.document.toolName })
        assertEquals(listOf(10, 10, 10, 6, 1), requests.map { it.size })
        assertEquals(listOf("明天的天气"), requests.last())

        val updated = documents.dropLast(1) + document("weather_tool").copy(description = "Updated weather forecast")
        val refreshed = reopened.search("明天的天气", updated, 4, settings)
        assertEquals(listOf("weather_tool"), refreshed?.map { it.document.toolName })
        assertEquals(listOf(10, 10, 10, 6, 1, 2), requests.map { it.size })
        assertTrue(requests.last().last().contains("Updated weather forecast"))

        val newRoute = settings.copy(
            mcpToolSemanticConfig = settings.mcpToolSemanticConfig.copy(baseUrl = "https://another.example/v1/"),
        )
        val rerouted = reopened.search("明天的天气", updated, 4, newRoute)
        assertEquals(listOf("weather_tool"), rerouted?.map { it.document.toolName })
        assertEquals(listOf(10, 10, 10, 6, 1, 2, 10, 10, 10, 6), requests.map { it.size })
    }

    @Test
    fun invalidVectorsSignalLexicalFallback() {
        val documents = listOf(document("weather_tool"))
        assertNull(rankEmbeddedTools(documents, listOf(listOf(1f, 0f), listOf(1f)), 1))
        assertNull(rankEmbeddedTools(documents, listOf(listOf(1f), listOf(Float.NaN)), 1))
        assertNull(rankEmbeddedTools(documents, listOf(listOf(1f)), 1))
    }

    private fun document(name: String) = ToolSearchDocument(
        serverId = "server", serverName = "Utilities", toolName = name,
        description = "Weather forecast", nameTokens = name, serverNameTokens = "utilities", paramKeyTokens = "city",
    )
}
