package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchToolsPayloadTest {
    @Test
    fun `search response clips item count text and total compact payload while preserving citation fields`() {
        val payload = JsonObject(
            mapOf(
                "answer" to JsonPrimitive("A".repeat(2_000)),
                "items" to JsonArray(List(10) { index ->
                    buildJsonObject {
                        put("title", "Result $index")
                        put("url", "https://example.com/$index")
                        put("text", "Snippet $index. ".repeat(100))
                    }
                }),
            ),
        )

        val clipped = clipSearchResponse(payload) { "id$it" }
        val items = clipped.getValue("items").jsonArray
        val first = items.first().jsonObject

        assertEquals(SEARCH_RESULT_LIMIT, items.size)
        assertEquals("id0", first.getValue("id").jsonPrimitive.content)
        assertEquals("1", first.getValue("index").jsonPrimitive.content)
        assertEquals("Result 0", first.getValue("title").jsonPrimitive.content)
        assertEquals("https://example.com/0", first.getValue("url").jsonPrimitive.content)
        assertTrue(first.getValue("text").jsonPrimitive.content.length <= SEARCH_ITEM_TEXT_CHAR_LIMIT)
        assertTrue(clipped.toString().length <= SEARCH_RESPONSE_CHAR_BUDGET)
    }

    @Test
    fun `scrape response clips page content and marks the preserved URL as truncated`() {
        val url = "https://example.com/article"
        val payload = JsonObject(
            mapOf(
                "urls" to JsonArray(
                    listOf(
                        buildJsonObject {
                            put("url", url)
                            put("content", "正文段落 ".repeat(10_000))
                            put("metadata", buildJsonObject { put("title", "长文章") })
                        },
                    ),
                ),
            ),
        )

        val clipped = clipScrapeResponse(payload)
        val item = clipped.getValue("urls").jsonArray.single().jsonObject

        assertEquals(url, item.getValue("url").jsonPrimitive.content)
        assertTrue(item.getValue("content").jsonPrimitive.content.length <= SCRAPE_CONTENT_CHAR_LIMIT + 1)
        assertEquals("true", item.getValue("truncated").jsonPrimitive.content)
        assertEquals("长文章", item.getValue("metadata").jsonObject.getValue("title").jsonPrimitive.content)
        assertTrue(clipped.toString().length <= SCRAPE_RESPONSE_CHAR_BUDGET)
    }
}
