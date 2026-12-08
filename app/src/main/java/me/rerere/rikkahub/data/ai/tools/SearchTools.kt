package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import kotlin.uuid.Uuid

internal const val SEARCH_RESPONSE_CHAR_BUDGET = 5_600
internal const val SEARCH_RESULT_LIMIT = 6
internal const val SEARCH_ITEM_TEXT_CHAR_LIMIT = 650
internal const val SCRAPE_RESPONSE_CHAR_BUDGET = 7_800
internal const val SCRAPE_CONTENT_CHAR_LIMIT = 7_000
private const val SEARCH_ANSWER_CHAR_LIMIT = 600

internal fun clipSearchResponse(
    payload: JsonObject,
    idForResult: (Int) -> String,
): JsonObject {
    val answer = payload["answer"]?.jsonPrimitive?.contentOrNull?.take(SEARCH_ANSWER_CHAR_LIMIT)
    val items = (payload["items"] as? JsonArray).orEmpty()
        .take(SEARCH_RESULT_LIMIT)
        .mapIndexedNotNull { index, element ->
            val item = element as? JsonObject ?: return@mapIndexedNotNull null
            JsonObject(
                linkedMapOf(
                    "id" to JsonPrimitive(idForResult(index)),
                    "index" to JsonPrimitive(index + 1),
                    "title" to (item["title"] ?: JsonNull),
                    "url" to (item["url"] ?: JsonNull),
                    "text" to JsonPrimitive(
                        item["text"]?.jsonPrimitive?.contentOrNull.orEmpty().take(SEARCH_ITEM_TEXT_CHAR_LIMIT),
                    ),
                ),
            )
        }.toMutableList()

    fun response(): JsonObject = buildJsonObject {
        if (answer != null) put("answer", answer)
        put("items", JsonArray(items))
    }

    var result = response()
    while (result.toString().length > SEARCH_RESPONSE_CHAR_BUDGET && items.isNotEmpty()) {
        val lastIndex = items.lastIndex
        val lastItem = items[lastIndex]
        val text = lastItem["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val overflow = result.toString().length - SEARCH_RESPONSE_CHAR_BUDGET
        if (text.isNotEmpty() && text.length > overflow + 2) {
            val retainedChars = (text.length - overflow - 2).coerceAtLeast(0)
            items[lastIndex] = JsonObject(lastItem + ("text" to JsonPrimitive(text.take(retainedChars).trimEnd() + "…")))
        } else {
            items.removeAt(lastIndex)
        }
        result = response()
    }
    return result
}

internal fun clipScrapeResponse(payload: JsonObject): JsonObject {
    val sourceUrls = (payload["urls"] as? JsonArray).orEmpty()
    val urls = mutableListOf<JsonObject>()
    fun response() = JsonObject(mapOf("urls" to JsonArray(urls)))

    for (element in sourceUrls) {
        val source = element as? JsonObject ?: continue
        val content = source["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val existingTruncated = source["truncated"]?.jsonPrimitive?.contentOrNull == "true"
        var low = 0
        var high = minOf(content.length, SCRAPE_CONTENT_CHAR_LIMIT)
        var accepted: JsonObject? = null
        while (low <= high) {
            val length = (low + high) ushr 1
            val wasTruncated = existingTruncated || length < content.length
            val clippedContent = content.take(length).let { if (wasTruncated && it.isNotEmpty()) "$it…" else it }
            val fields = linkedMapOf<String, JsonElement>(
                "url" to (source["url"] ?: JsonPrimitive("")),
                "content" to JsonPrimitive(clippedContent),
            )
            source["metadata"]?.let { fields["metadata"] = it }
            if (wasTruncated) fields["truncated"] = JsonPrimitive(true)
            val candidatePayload = JsonObject(mapOf("urls" to JsonArray(urls + JsonObject(fields))))
            if (candidatePayload.toString().length <= SCRAPE_RESPONSE_CHAR_BUDGET) {
                accepted = JsonObject(fields)
                low = length + 1
            } else {
                high = length - 1
            }
        }
        val next = accepted ?: break
        urls += next
    }
    return response()
}

fun createSearchTools(settings: Settings): Set<Tool> {
    return buildSet {
        add(
            Tool(
                name = "search_web",
                description = """
                    Search the web for up-to-date or specific information.
                    Use this when the user asks for the latest news, current facts, or needs verification.
                    Generate focused keywords and run multiple searches if needed.
                    Response format:
                    - items[].id (short id), title, url, text

                    Citations:
                    - After using results, add `[citation,domain](id)` after the sentence.
                    - Multiple citations are allowed.
                    - If no results are cited, omit citations.

                    Example:
                    The capital of France is Paris. [citation,example.com](abc123)
                    The population is about 2.1 million. [citation,example.com](abc123) [citation,example2.com](def456)
                    """.trimIndent(),
                parameters = {
                    val options = settings.searchServices.getOrElse(
                        index = settings.searchServiceSelected,
                        defaultValue = { SearchServiceOptions.DEFAULT })
                    val service = SearchService.getService(options)
                    service.parameters(options)
                },
                execute = {
                    val options = settings.searchServices.getOrElse(
                        index = settings.searchServiceSelected,
                        defaultValue = { SearchServiceOptions.DEFAULT })
                    val service = SearchService.getService(options)
                    val result = service.search(
                        params = it.jsonObject,
                        commonOptions = settings.searchCommonOptions,
                        serviceOptions = options,
                    )
                    val payload = JsonInstant.encodeToJsonElement(result.getOrThrow()).jsonObject
                    val clipped = clipSearchResponse(payload) { Uuid.random().toString().take(6) }
                    listOf(UIMessagePart.Text(clipped.toString()))
                }
            )
        )

        val options = settings.searchServices.getOrElse(
            index = settings.searchServiceSelected,
            defaultValue = { SearchServiceOptions.DEFAULT })
        val service = SearchService.getService(options)
        if (service.scrapingParameters(options) != null) {
            add(
                Tool(
                    name = "scrape_web",
                    description = """
                        Scrape a URL for detailed page content.
                        Use this when the user requests content from a specific page or when search snippets are insufficient.
                        Avoid using it for common questions unless the user asks.
                        """.trimIndent(),
                    parameters = {
                        val options = settings.searchServices.getOrElse(
                            index = settings.searchServiceSelected,
                            defaultValue = { SearchServiceOptions.DEFAULT })
                        val service = SearchService.getService(options)
                        service.scrapingParameters(options)
                    },
                    execute = {
                        val options = settings.searchServices.getOrElse(
                            index = settings.searchServiceSelected,
                            defaultValue = { SearchServiceOptions.DEFAULT })
                        val service = SearchService.getService(options)
                        val result = service.scrape(
                            params = it.jsonObject,
                            commonOptions = settings.searchCommonOptions,
                            serviceOptions = options,
                        )
                        val payload = JsonInstant.encodeToJsonElement(result.getOrThrow()).jsonObject
                        listOf(UIMessagePart.Text(clipScrapeResponse(payload).toString()))
                    }
                ))
        }
    }
}
