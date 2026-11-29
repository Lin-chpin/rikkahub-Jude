package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.CompressOpenAIConfig
import me.rerere.rikkahub.data.datastore.McpToolSemanticConfig
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpToolSemanticSearchTest {
    @Test
    fun resolvesExplicitConnectedModelUuidAndKeepsItsSubscriptionProvider() {
        val selectedModel = Model(modelId = "selected-gemini-model")
        val currentChatModel = Model(modelId = "current-chat-model")
        val provider = ProviderSetting.Google(
            name = "Gemini subscription",
            authType = GoogleAuthType.GEMINI_SUBSCRIPTION,
            models = listOf(selectedModel, currentChatModel),
        )
        val settings = Settings(
            mcpToolSemanticConfig = McpToolSemanticConfig(enabled = true, modelUuid = selectedModel.id),
            providers = listOf(provider),
        )

        val target = resolveMcpToolSemanticTarget(settings, currentChatModel)

        assertEquals(selectedModel, target?.model)
        assertEquals(GoogleAuthType.GEMINI_SUBSCRIPTION, (target?.providerSetting as? ProviderSetting.Google)?.authType)
    }

    @Test
    fun fallsBackToCurrentChatModelWhenNoMcpModelWasSelected() {
        val currentChatModel = Model(modelId = "codex-chat-model")
        val provider = ProviderSetting.OpenAI(
            name = "ChatGPT subscription",
            authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
            models = listOf(currentChatModel),
        )
        val settings = Settings(
            mcpToolSemanticConfig = McpToolSemanticConfig(enabled = true),
            providers = listOf(provider),
        )

        val target = resolveMcpToolSemanticTarget(settings, currentChatModel)

        assertEquals(currentChatModel, target?.model)
        assertEquals(OpenAIAuthType.CHATGPT_SUBSCRIPTION, (target?.providerSetting as? ProviderSetting.OpenAI)?.authType)
    }

    @Test
    fun unavailableSavedModelFallsBackToCurrentChatModelLikeCompression() {
        val currentChatModel = Model(modelId = "current-chat-model")
        val provider = ProviderSetting.OpenAI(name = "Connected", models = listOf(currentChatModel))
        val settings = Settings(
            mcpToolSemanticConfig = McpToolSemanticConfig(enabled = true, modelUuid = Model().id),
            providers = listOf(provider),
        )

        assertEquals(currentChatModel, resolveMcpToolSemanticTarget(settings, currentChatModel)?.model)
    }

    @Test
    fun independentApiUsesItsOwnEndpointAndSelectedChatModel() {
        val settings = Settings(
            compressOpenAIConfig = CompressOpenAIConfig(
                enabled = true,
                apiKey = "compression-key",
                baseUrl = "https://compression.example/v1",
            ),
            mcpToolSemanticConfig = McpToolSemanticConfig(
                enabled = true,
                useSeparateApi = true,
                apiKey = "mcp-key",
                baseUrl = "https://mcp.example/v1",
                chatModelId = "mcp-chat-model",
                chatCompletionsPath = "/chat/completions",
            ),
        )

        val target = resolveMcpToolSemanticTarget(settings, currentChatModel = null)
        val provider = target?.providerSetting as? ProviderSetting.OpenAI

        assertEquals("mcp-chat-model", target?.model?.modelId)
        assertEquals("mcp-key", provider?.apiKey)
        assertEquals("https://mcp.example/v1", provider?.baseUrl)
    }

    @Test
    fun independentApiWithoutASelectedModelDoesNotInventOne() {
        val settings = Settings(
            mcpToolSemanticConfig = McpToolSemanticConfig(
                enabled = true,
                useSeparateApi = true,
                apiKey = "mcp-key",
            ),
        )

        assertNull(resolveMcpToolSemanticTarget(settings, currentChatModel = null))
    }

    @Test
    fun disabledSemanticSearchHasNoModelTarget() {
        assertNull(resolveMcpToolSemanticTarget(Settings(), currentChatModel = Model(modelId = "chat")))
    }

    @Test
    fun semanticRankingModelDoesNotCarryChatModelBuiltInTools() {
        val chatModel = Model(
            modelId = "gemini-chat",
            tools = setOf(BuiltInTools.Search, BuiltInTools.UrlContext),
        )

        assertTrue(semanticRankingModel(chatModel).tools.isEmpty())
    }

    @Test
    fun semanticRankingParsesJsonFromMarkdownAndPreservesReturnedOrder() {
        val weather = document("weather_tool")
        val calendar = document("calendar_tool")
        val parsed = McpToolSemanticSearch.parseRankedDocumentIds(
            """```json
                {"tool_ids":["${calendar.documentId}","${weather.documentId}"]}
                ```""".trimIndent(),
        )

        assertEquals(listOf(calendar.documentId, weather.documentId), parsed)
    }

    @Test
    fun semanticRankingPromptIncludesQueryAndToolMetadata() {
        val weather = document("weather_tool").copy(description = "Forecast for a city")
        val prompt = McpToolSemanticSearch.buildRankingPrompt("明天的天气", listOf(weather))

        assertTrue(prompt.contains("明天的天气"))
        assertTrue(prompt.contains(weather.documentId))
        assertTrue(prompt.contains("Forecast for a city"))
    }

    private fun document(toolName: String) = ToolSearchDocument(
        serverId = "server",
        serverName = "Utilities",
        toolName = toolName,
        description = "",
        nameTokens = toolName,
        serverNameTokens = "utilities",
        paramKeyTokens = "",
    )
}
