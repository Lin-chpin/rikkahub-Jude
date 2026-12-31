package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

// 先按原规则生成菜单，再在全局预算内插入提示。工具顺序、固定项和完整帮助不受影响。
internal class McpParameterPriority {
    private data class Hint(val offset: Int, val score: Int, val key: String, val text: String)
    private val hints = mutableListOf<Hint>()

    fun collect(offset: Int, properties: JsonObject, required: Collection<String>, proxy: Boolean) {
        val mandatory = required.toSet()
        for ((key, value) in properties) {
            if (key in mandatory || !safeName.matches(key)) continue
            val field = value as? JsonObject ?: continue
            val type = (field["type"] as? JsonPrimitive)?.contentOrNull
            if (type !in scalarTypes) continue
            val name = key.lowercase().replace("_", "").replace("-", "")
            val score = when (name) {
                "limit", "maxcount", "topk", "count", "maxresults", "head", "tail" -> 100
                "query", "filter", "keyword", "search", "q" -> 95
                "overwrite", "dryrun", "recursive", "force" -> 90
                "scope", "range", "target", "depth", "start", "end", "startdate", "enddate" -> 80
                "mode", "type", "action", "format" -> 75
                "sort", "sortby", "order", "direction" -> 65
                "debug", "verbose", "timeout", "cursor", "offset", "page" -> continue
                else -> when {
                    name.endsWith("limit") -> 85
                    type == "boolean" -> 50
                    else -> continue
                }
            }
            val choices = (field["enum"] as? JsonArray)?.takeIf { values ->
                type == "string" && values.size in 1..4 && values.all {
                    it is JsonPrimitive && it.isString && shortValue.matches(it.content)
                }
            }
            // 不把任意字符串默认值、描述或嵌套内容带入常驻提示。
            val default = (field["default"] as? JsonPrimitive)?.takeIf {
                !it.isString && it.content.length <= 12 && when (type) {
                    "boolean" -> it.booleanOrNull != null
                    "number", "integer" -> it.doubleOrNull?.isFinite() == true
                    else -> false
                }
            }
            val defaultLabel = default?.content ?: (field["default"] as? JsonPrimitive)
                ?.takeIf { choices != null && it.isString && it in choices }?.content
            val detail = (choices?.joinToString("|") { (it as JsonPrimitive).content } ?: type) + (defaultLabel?.let { "=$it" } ?: "")
            val text = if (proxy) ",[$key:$detail]" else " [--$key $detail]"
            hints += Hint(offset, score + if (choices != null) 3 else 0, key, text)
        }
    }

    fun enrich(base: String): String {
        if (hints.isEmpty()) return base
        var remaining = estimatedTokens(base) * 15 / 100
        val selected = sortedMapOf<Int, MutableList<String>>()
        for (hint in hints.sortedWith(compareByDescending<Hint> { it.score }.thenBy { it.offset }.thenBy { it.key })) {
            if (selected[hint.offset]?.size == 2) continue
            val cost = estimatedTokens(hint.text)
            if (cost > remaining) continue
            remaining -= cost
            selected.getOrPut(hint.offset) { mutableListOf() }.add(hint.text)
        }
        return buildString {
            var previous = 0
            for ((offset, fields) in selected) {
                append(base, previous, offset)
                fields.forEach { field ->
                    append(if (lastOrNull() == '(') field.removePrefix(",") else field)
                }
                previous = offset
            }
            append(base, previous, base.length)
        }
    }

    companion object {
        private val scalarTypes = setOf("integer", "number", "string", "boolean")
        private val safeName = Regex("[a-zA-Z0-9_.-]{1,64}")
        private val shortValue = Regex("[a-zA-Z0-9_.-]{1,16}")

        // 不依赖当前模型的分词器，避免切换模型或聊天内容导致前缀变化。
        internal fun estimatedTokens(text: String): Int {
            var tokens = 0
            var run = 0
            for (c in text) {
                if (c.code < 128 && c.isLetterOrDigit()) {
                    if (run++ % 4 == 0) tokens++
                } else {
                    run = 0
                    if (c != ' ') tokens++
                }
            }
            return tokens
        }
    }
}
