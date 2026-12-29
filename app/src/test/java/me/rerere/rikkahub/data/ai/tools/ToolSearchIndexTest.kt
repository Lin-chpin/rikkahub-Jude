package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSearchIndexTest {
    @Test
    fun preloadFindsSpecificTermsInSentencesAndSkipsUnrelatedMessages() {
        val weather = document("forecast", description = "查询城市天气预报")
        val tools = listOf(weather, document("hotels", description = "查询城市酒店"), document("readCalendar", "read calendar"))
        val chinese = ToolSearchIndex.preloadKeyword("请帮我查询北京天气", tools)
        assertEquals("天气", chinese)
        assertEquals(listOf(weather), ToolSearchIndex.fallbackSearch(requireNotNull(chinese), tools, 2).map { it.document })
        assertEquals("calendar", ToolSearchIndex.preloadKeyword("Please check my calendar tomorrow", tools))
        assertEquals(null, ToolSearchIndex.preloadKeyword("帮我查询一下", tools))
        assertEquals(null, ToolSearchIndex.preloadKeyword("How are you?", tools))
        assertEquals(null, ToolSearchIndex.preloadKeyword("随便聊聊", tools))
    }

    @Test
    fun identifierSplittingHandlesCamelSnakeAndKebabCase() {
        assertEquals("get user info", ToolSearchIndex.splitIdentifier("getUserInfo"))
        assertEquals("get user info", ToolSearchIndex.splitIdentifier("get_user-info"))
    }

    @Test
    fun bm25OrderIsPreservedForAllowedDocuments() {
        val user = document("user", nameTokens = "get user profile")
        val weather = document("weather", nameTokens = "get weather")
        val matches = ToolSearchIndex.rankByBm25Order(
            allowedById = mapOf(user.documentId to user, weather.documentId to weather),
            bm25DocumentIds = sequenceOf(weather.documentId, user.documentId),
            limit = 6,
        )

        assertEquals(listOf("weather", "user"), matches.map { it.document.toolName })
        assertTrue(matches.none { it.usedFallback })
    }

    @Test
    fun prefixAndSubstringFallbackFindEnglishAndChineseDescriptions() {
        val profile = document("profile", nameTokens = "get user profile")
        val weather = document("weather", nameTokens = "forecast", description = "查询城市天气预报")

        val english = ToolSearchIndex.fallbackSearch("user prof", listOf(profile), limit = 6)
        val chinese = ToolSearchIndex.fallbackSearch("天气", listOf(weather), limit = 6)

        assertEquals(listOf("profile"), english.map { it.document.toolName })
        assertEquals(listOf("weather"), chinese.map { it.document.toolName })
        assertTrue(english.all { it.usedFallback } && chinese.all { it.usedFallback })
    }

    @Test
    fun bm25ResultsRespectTheAssistantAllowedToolSet() {
        val allowed = document("allowed")
        val hidden = document("hidden")
        val matches = ToolSearchIndex.rankByBm25Order(
            allowedById = mapOf(allowed.documentId to allowed),
            bm25DocumentIds = sequenceOf(hidden.documentId, allowed.documentId),
            limit = 6,
        )

        assertEquals(listOf("allowed"), matches.map { it.document.toolName })
        assertFalse(matches.any { it.document.toolName == "hidden" })
    }

    @Test
    fun stopsReadingRankedRowsWhenTheAllowedResultLimitIsReached() {
        val allowed = document("allowed")
        val rankedIds = sequence {
            yield("hidden")
            yield(allowed.documentId)
            error("The remaining cursor rows should not be read")
        }
        val matches = ToolSearchIndex.rankByBm25Order(mapOf(allowed.documentId to allowed), rankedIds, limit = 1)

        assertEquals(listOf(allowed), matches.map { it.document })
    }

    private fun document(
        toolName: String,
        nameTokens: String = toolName,
        description: String = "",
    ) = ToolSearchDocument(
        serverId = "server-id",
        serverName = "server",
        toolName = toolName,
        description = description,
        nameTokens = nameTokens,
        serverNameTokens = "server",
        paramKeyTokens = "",
    )
}
