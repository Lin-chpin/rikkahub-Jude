package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.datastore.McpToolEmbeddingConfig
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpToolEmbeddingSearchTest {
    @Test
    fun resolvesSeparateOpenAiCompatibleEndpointAndDefaultModel() {
        val settings = Settings(
            mcpToolEmbeddingConfig = McpToolEmbeddingConfig(
                enabled = true,
                useSeparateApi = true,
                apiKey = "test-key",
                baseUrl = "https://proxy.example/v1/",
            ),
        )

        assertEquals(
            McpToolEmbeddingEndpoint.OpenAiCompatible(
                modelId = "text-embedding-3-small",
                apiKey = "test-key",
                baseUrl = "https://proxy.example/v1",
            ),
            resolveMcpToolEmbeddingEndpoint(settings),
        )
    }

    @Test
    fun choosesGoogleEmbeddingDefaultForGoogleApiEndpoint() {
        val endpoint = resolveMcpToolEmbeddingEndpoint(
            Settings(
                mcpToolEmbeddingConfig = McpToolEmbeddingConfig(
                    enabled = true,
                    useSeparateApi = true,
                    apiKey = "google-key",
                    baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                ),
            ),
        )

        assertEquals(
            McpToolEmbeddingEndpoint.GoogleApiKey(
                modelId = "gemini-embedding-001",
                apiKey = "google-key",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            ),
            endpoint,
        )
    }

    @Test
    fun disabledConfigDoesNotResolveAnEndpoint() {
        assertNull(resolveMcpToolEmbeddingEndpoint(Settings()))
    }

    @Test
    fun ranksOnlyAvailableCompatibleVectorsByCosineSimilarity() {
        val closer = document("weather_tool")
        val farther = document("calendar_tool")
        val noVector = document("other_tool")

        val matches = McpToolEmbeddingSearch.rankByCosine(
            query = floatArrayOf(1f, 0f),
            documents = listOf(farther, noVector, closer),
            vectorsByDocumentId = mapOf(
                closer.documentId to floatArrayOf(0.95f, 0.05f),
                farther.documentId to floatArrayOf(0.1f, 0.9f),
                noVector.documentId to floatArrayOf(1f),
            ),
            limit = 2,
        )

        assertEquals(listOf(closer, farther), matches.map { it.document })
        assertEquals(listOf(0, 1), matches.map { it.rank })
        assertTrue(matches.none { it.usedFallback })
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
