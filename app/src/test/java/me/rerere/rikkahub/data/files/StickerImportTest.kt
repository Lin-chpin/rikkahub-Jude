package me.rerere.rikkahub.data.files

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.ui.pages.setting.saveSticker
import me.rerere.rikkahub.ui.pages.setting.stickerImportAdditions
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class StickerImportTest {
    @Test
    fun acceptsBothOrdersWordPunctuationAndControlCharacters() {
        val raw = "\uFEFF**开心**：\thttps://img.test/1.jpg\u0007\r\n" +
            "| *http://img.test/2.png?sig=a-b* | 拥抱 |\n" +
            "https://img.test/1.jpg - 重复\n坏行\nhttps://img.test/3\n哭 https:///bad"
        for (format in listOf("txt", "doc", "docx")) {
            val batch = parseStickerBatch(raw, format)
            assertEquals(3, batch.invalid)
            assertEquals(3, batch.items.size)
            assertEquals(listOf("开心", "拥抱"), batch.newItems(emptyList()).map { it.description })
            val remaining = batch.newItems(listOf(Sticker(url = "https://IMG.test/1.jpg", description = "原图")))
            assertEquals("http://img.test/2.png?sig=a-b", remaining.single().url)
        }
    }

    @Test
    fun jsonAliasesAndInvalidRows() {
        val batch = parseStickerBatch("""[
          {"url":"https://a.test","desc":"笑","group":"猫"},
          {"url":"https://b.test","name":"哭"},
          {"url":"https://c.test","title":"怒"},
          {"url":"https://d.test","description":"走"},
          {"url":"file:///tmp","title":"坏链接"},
          {"url":"https://e.test","description":0}, null]""", "json")
        assertEquals(3, batch.invalid)
        assertEquals(listOf("笑", "哭", "怒", "走"), batch.items.map { it.description })
        assertEquals("猫", batch.items.first().group)
    }

    @Test
    fun wordParserFailuresDoNotBecomeInvalidRows() {
        for (text in listOf("Error parsing DOCX file: corrupt", "Error parsing document XML: bad",
            "Unable to find document content in DOCX file")) {
            assertTrue(runCatching { parseStickerBatch(text, "docx") }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test
    fun editingPreservesNewerUsageAndCannotReviveDeletedItems() {
        val old = Sticker(url = "https://a.test", description = "笑")
        val current = listOf(old.copy(lastUsedAt = 123, emotionTags = listOf("开心")))
        val edited = current.saveSticker(old.copy(enabled = false, group = "  有趣  "), false)!!.single()
        assertEquals(123L, edited.lastUsedAt)
        assertEquals(listOf("开心"), edited.emotionTags)
        assertEquals("有趣", edited.group)
        assertNull(current.saveSticker(old, true))
        assertNull(emptyList<Sticker>().saveSticker(old, false))
    }

    @Test
    fun completeSettingsRoundTripAndLegacyDefaults() {
        val item = Sticker(url = "https://img.test/a", description = "猫", group = "喵", enabled = false, lastUsedAt = 4, emotionTags = listOf("害羞"))
        val settings = Settings(stickersEnabled = true, stickers = listOf(item), stickerGroups = listOf("空组", "喵"))
        val restored = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(settings))
        assertEquals(item, restored.stickers.single())
        assertTrue(restored.stickersEnabled)
        assertEquals(listOf("空组", "喵"), restored.stickerGroups)
        val legacy = JsonInstant.decodeFromString<Settings>("{}")
        assertFalse(legacy.stickersEnabled)
        assertTrue(legacy.stickers.isEmpty())
        assertTrue(legacy.stickerGroups.isEmpty())
        assertTrue(JsonInstant.decodeFromString<Sticker>("""{"url":"https://img.test/a","description":"猫"}""").emotionTags.isEmpty())
    }

    @Test
    fun suggestsGroupUsingTheLastExtensionWhenPresent() {
        assertEquals("小狗.日常", suggestedStickerGroup(" 小狗.日常.txt"))
        assertEquals("没有后缀", suggestedStickerGroup(" 没有后缀 "))
        assertNull(suggestedStickerGroup("  "))
        assertNull(suggestedStickerGroup(" .json"))
    }

    @Test
    fun importsToSelectedOrFileGroupsAndSkipsExistingUrls() {
        val batch = parseStickerBatch(
            """[
                {"url":"https://img.test/a","description":"existing","group":"旧组"},
                {"url":"https://img.test/b","description":"笑","group":"  猫  "},
                {"url":"https://img.test/c","description":"哭","group":" "},
                {"url":"https://IMG.test/b","description":"重复","group":"不会出现"}
            ]""",
            "json",
        )
        val existing = listOf(Sticker(url = "https://IMG.test/a", description = "原图"))
        val json = stickerImportResult(batch, "小狗.日常.json", "json")
        assertTrue(json.canKeepFileGroups)
        assertEquals("小狗.日常", json.suggestedGroup)
        assertFalse(stickerImportResult(batch, "file.txt", "txt").canKeepFileGroups)
        val preserve = stickerImportAdditions(json.batch, existing, "覆盖", keepFileGroups = true)
        assertEquals(listOf("猫", null), preserve.map(Sticker::group))
        val override = stickerImportAdditions(json.batch, existing, " 指定 ", keepFileGroups = false)
        assertEquals(listOf("指定", "指定"), override.map(Sticker::group))
        val unspecified = stickerImportAdditions(json.batch, existing, null, keepFileGroups = false)
        assertTrue(unspecified.all { it.group == null })
        assertEquals(listOf("笑", "哭"), override.map(Sticker::description))
    }
}
