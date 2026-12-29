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
import me.rerere.rikkahub.ui.pages.setting.emotionBatchGroups
import me.rerere.rikkahub.ui.pages.setting.saveSticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
                StickerEmotionPreview(first).withSuggestion(listOf("陶醉", "害羞")),
                StickerEmotionPreview(empty).withSuggestion(emptyList()),
                StickerEmotionPreview(stale).withSuggestion(listOf("陶醉", "害羞")),
                StickerEmotionPreview(missing).withSuggestion(listOf("陶醉", "害羞")),
            ),
        )
        assertEquals(2, result.skipped)
        assertEquals(first.copy(group = "新建分组", emotionTags = listOf("陶醉", "害羞")), result.stickers[0])
        assertEquals(empty, result.stickers[1])
        assertEquals(stale.copy(description = "改过了"), result.stickers[2])
        assertNull(stickerEmotionTagsFromInput("开心，开心"))
        assertEquals(listOf("开心", "高兴"), stickerEmotionTagsFromInput(" 开心、高兴 "))
    }

    @Test fun failedAndEmptySuggestionsAllowManualTagsAndIgnoreRetries() {
        val sticker = Sticker(url = "one", description = "发呆")
        for (response in listOf(null, emptyList<String>())) {
            val failed = StickerEmotionPreview(sticker).withSuggestion(response)
            assertEquals(true, failed.failed)
            assertFalse(failed.checked)
            val edited = requireNotNull(failed.edited(0, " Calm "))
            assertNull(edited.edited(1, "calm"))
            assertNull(edited.edited(1, "开心、委屈"))
            assertNull(edited.edited(1, " "))
            assertFalse(edited.failed)
            assertEquals(edited, edited.withSuggestion(listOf("开心", "害羞")))
            assertEquals(edited, edited.withSuggestion(null))
            val saved = applyStickerEmotions(listOf(sticker), listOf(edited))
            assertEquals(listOf("Calm"), saved.stickers.single().emotionTags)
            assertFalse(requireNotNull(edited.edited(0, null)).checked)
        }
    }

    @Test fun recognitionKeepsSourceOrderThenGroupsMissingFirstAndPreservesManualChanges() {
        val original = Sticker(url = "one", description = "开心")
        val existing = Sticker(url = "two", description = "微笑", emotionTags = listOf("开心"))
        val blank = Sticker(url = "three", description = "发呆")
        val success = StickerEmotionPreview(original).withSuggestion(listOf("喜欢", "满足"))
        val failed = StickerEmotionPreview(existing).withSuggestion(null)
        val empty = StickerEmotionPreview(blank).withSuggestion(emptyList())
        val rows = listOf(success, failed, empty)
        assertEquals(listOf(rows), emotionBatchGroups(rows, running = true))
        assertEquals(listOf(listOf(failed, empty), listOf(success)), emotionBatchGroups(rows, running = false))
        assertEquals(listOf(failed, empty), rows.filter { it.retryable })

        val keepOriginal = failed.copy(checked = true)
        assertFalse(keepOriginal.retryable)
        assertTrue(keepOriginal.copy(checked = false).retryable)
        val added = requireNotNull(empty.edited(0, "愣住"))
        val cleared = requireNotNull(failed.edited(0, null))
        val revised = listOf(success.copy(checked = false), cleared, added)
        assertEquals(listOf(listOf(cleared), listOf(revised.first(), added)), emotionBatchGroups(revised, false))
        assertFalse(revised.any { it.retryable })
        val saved = applyStickerEmotions(listOf(original, existing, blank), revised)
        assertEquals(listOf(original, existing.copy(emotionTags = emptyList()),
            blank.copy(emotionTags = listOf("愣住"))), saved.stickers)
        assertEquals(listOf(listOf(added)), emotionBatchGroups(listOf(added), false))
    }

    @Test fun editingAndClearingReplaceOnlySelectedTagsAndSkipConcurrentChanges() {
        val sticker = Sticker(url = "one", description = "发呆", emotionTags = listOf("惊讶"))
        val suggested = StickerEmotionPreview(sticker).withSuggestion(listOf("喜欢", "心动"))
        val edited = requireNotNull(suggested.edited(0, "开心")?.edited(1, null)?.edited(1, "害羞"))
        val clear = requireNotNull(StickerEmotionPreview(sticker).withSuggestion(null).edited(0, null))
        val latest = sticker.copy(lastUsedAt = 99, enabled = false)
        fun save(row: StickerEmotionPreview) = applyStickerEmotions(listOf(latest), listOf(row)).stickers.single()
        assertEquals(latest.copy(emotionTags = listOf("开心", "害羞")), save(edited))
        assertEquals(latest.copy(emotionTags = emptyList()), save(clear))
        assertEquals(latest, save(clear.copy(checked = false)))
        for (other in listOf(latest.copy(emotionTags = listOf("新词")), latest.copy(url = "new"))) {
            val result = applyStickerEmotions(listOf(other), listOf(clear))
            assertEquals(1, result.skipped)
            assertEquals(other, result.stickers.single())
        }
    }

    @Test fun suggestionsRespectCapacityWithoutSilentlyTruncatingLegacyTags() {
        val existing = List(5) { "word $it" }
        val sticker = Sticker(url = "one", description = "发呆", emotionTags = existing)
        val full = StickerEmotionPreview(sticker).withSuggestion(listOf("WORD 1", "开心", "心动"))
        assertEquals(existing + "开心", full.tags)
        assertNull(full.edited(6, "惊讶"))
        val legacy = sticker.copy(emotionTags = existing + listOf("惊讶", "害羞"))
        val preview = StickerEmotionPreview(legacy).withSuggestion(listOf("开心", "心动"))
        assertFalse(preview.selectable)
        assertEquals(legacy.emotionTags, preview.tags)
        val reduced = requireNotNull(preview.edited(6, null))
        assertEquals(existing + "惊讶", applyStickerEmotions(listOf(legacy), listOf(reduced)).stickers.single().emotionTags)
    }
}
