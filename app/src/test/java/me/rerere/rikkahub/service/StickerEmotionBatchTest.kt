package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.CompressOpenAIConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.ui.pages.setting.saveSticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class StickerEmotionBatchTest {
    @Test fun manualTagsAllowEmptySingleAndSixButRejectSeven() {
        assertEquals(emptyList<String>(), validateManualStickerEmotionTags(listOf("", " ")))
        assertEquals(listOf("开心"), validateManualStickerEmotionTags(splitStickerEmotionInput(" 开心、开心，  ")))
        assertEquals(listOf("Happy", "害羞"), validateManualStickerEmotionTags(splitStickerEmotionInput("Happy,happy、害羞")))
        val six = listOf("开心", "委屈", "无语", "害羞", "生气", "疲惫")
        assertEquals(six, validateManualStickerEmotionTags(six))
        assertNull(validateManualStickerEmotionTags(six + "心动"))
    }

    @Test fun manualSavePersistsSingleTagAndDeletionPreservingLatestUse() {
        val current = Sticker(url = "https://img.test/a", description = "托腮", lastUsedAt = 10L,
            enabled = false, emotionTags = listOf("开心", "害羞"))
        val edited = current.copy(lastUsedAt = 0L, enabled = true, emotionTags = listOf("害羞"))
        assertEquals(current.copy(emotionTags = listOf("害羞")),
            listOf(current).saveSticker(edited, adding = false, emotionTagsChanged = true)?.single())
        assertEquals(current.copy(emotionTags = emptyList()),
            listOf(current).saveSticker(edited.copy(emotionTags = emptyList()), adding = false, emotionTagsChanged = true)?.single())
        assertEquals(current, listOf(current).saveSticker(edited, adding = false)?.single())
        assertNull(listOf(current).saveSticker(edited.copy(emotionTags = List(7) { "tag $it" }),
            adding = false, emotionTagsChanged = true))
    }

    @Test fun parsesFinalJsonAndLeavesInvalidOrDuplicateRowsForRetry() {
        val raw = """
            <think>[{"id":"one","tags":["惊讶","生气"]}]</think>
            最终结果如下：
            ```json
            [
              {"id":"one","tags":["害羞","心动"]},
              {"id":"empty","tags":[]},
              {"id":"duplicate","tags":["困倦","疲惫"]},
              {"id":"duplicate","tags":[]},
              {"id":"short","tags":["开心"]},
              {"id":"malformed","tags":["开心", 8]},
              {"id":"unknown","tags":["开心","高兴"]}
            ]
            ```
            完毕。
        """.trimIndent()
        val expected = setOf("one", "empty", "duplicate", "missing", "short", "malformed")
        assertEquals(mapOf("one" to listOf("害羞", "心动"), "empty" to emptyList<String>()), parseStickerEmotionResponse(raw, expected))
    }

    @Test fun failedBatchDoesNotBlockRemainingStickersAndRequestAvoidsUrlOrOtherFields() = runBlocking {
        val library = List(21) { Sticker(id = "id-$it", url = "https://img.test/private-$it", description = "画面 $it") }
        val results = mutableListOf<StickerEmotionSuggestion>()
        var count = 0
        generateStickerEmotionBatches(library, { results.addAll(it) }) { prompt ->
            assertFalse(prompt.contains("https://img.test/"))
            val rows = Json.parseToJsonElement(prompt.substringAfterLast('\n')).jsonArray
            assertEquals(setOf("id", "description"), rows.first().jsonObject.keys)
            if (++count == 1) error("temporary failure")
            """[{"id":"id-20","tags":["害羞","心动"]}]"""
        }
        assertEquals(2, count)
        val expectedTags = List<List<String>?>(20) { null } + listOf(listOf("害羞", "心动"))
        assertEquals(expectedTags, results.map { it.tags })
    }

    @Test fun onlyUnconfiguredCompressionFallsBackToChatModel() {
        val chat = Model(modelId = "chat")
        val compression = Model(modelId = "compression")
        val base = Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(chat, compression))), chatModelId = chat.id, assistants = emptyList())
        assertEquals("chat", resolveStickerEmotionModel(base)?.model?.modelId)
        assertEquals("compression", resolveStickerEmotionModel(base.copy(compressModelId = compression.id))?.model?.modelId)
        assertNull(resolveStickerEmotionModel(base.copy(compressModelId = Uuid.random())))
        val override = CompressOpenAIConfig(enabled = true, modelId = "custom-compression", baseUrl = "https://override.test")
        val resolved = resolveStickerEmotionModel(base.copy(compressOpenAIConfig = override))
        assertNotNull(resolved)
        assertEquals("custom-compression", resolved?.model?.modelId)
        assertEquals(override.baseUrl, (resolved?.provider as? ProviderSetting.OpenAI)?.baseUrl)
        assertNull(resolveStickerEmotionModel(base.copy(compressOpenAIConfig = override.copy(modelId = ""))))
    }

    @Test fun confirmationKeepsOriginalDescriptionAndMergesTagsIntoLatestSticker() {
        val first = Sticker(id = "one", url = "https://img.test/one", description = "闭眼托脸", emotionTags = listOf("陶醉"))
        val empty = first.copy(id = "empty", emotionTags = listOf("惬意"))
        val stale = first.copy(id = "stale")
        val missing = first.copy(id = "missing")
        val result = applyStickerEmotions(
            listOf(first.copy(group = "新建分组"), empty, stale.copy(description = "改过了")),
            listOf(
                StickerEmotionSuggestion(first, listOf("陶醉", "害羞")),
                StickerEmotionSuggestion(empty, emptyList()),
                StickerEmotionSuggestion(stale, listOf("陶醉", "害羞")),
                StickerEmotionSuggestion(missing, listOf("陶醉", "害羞")),
            ),
        )
        assertEquals(2, result.skipped)
        assertEquals(first.copy(group = "新建分组", emotionTags = listOf("陶醉", "害羞")), result.stickers[0])
        assertEquals(empty, result.stickers[1])
        assertEquals(stale.copy(description = "改过了"), result.stickers[2])
        assertNull(stickerEmotionTagsFromInput("开心，开心"))
        assertEquals(listOf("开心", "高兴"), stickerEmotionTagsFromInput(" 开心、高兴 "))
    }
}
