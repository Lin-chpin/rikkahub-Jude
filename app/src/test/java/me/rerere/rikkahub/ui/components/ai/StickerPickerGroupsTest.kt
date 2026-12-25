package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.data.model.Sticker
import org.junit.Assert.assertEquals
import org.junit.Test

class StickerPickerGroupsTest {
    @Test fun onlyPopulatedGroupsFollowSavedOrderWithUngroupedLast() {
        val stickers = listOf(
            Sticker(url = "https://images.test/a", description = "A", group = " first "),
            Sticker(url = "https://images.test/b", description = "B"),
            Sticker(url = "https://images.test/c", description = "C", group = "second"),
            Sticker(url = "https://images.test/d", description = "D", group = "legacy"),
        )
        assertEquals(listOf("second", "first", "legacy", ""), stickerPickerGroups(stickers, listOf("second", "empty", "first")))
        assertEquals(emptyList<String>(), stickerPickerGroups(emptyList(), listOf("empty")))
    }

    @Test fun preferredEmotionTagsAreSearchableWithinGroup() {
        val sticker = Sticker(url = "https://images.test/a", description = "捧着脸", group = "猫", emotionTags = listOf("心动", "害羞"))
        assertEquals(listOf(sticker), listOf(sticker).filterStickers("猫", "心动"))
        assertEquals(emptyList<Sticker>(), listOf(sticker).filterStickers("狗", "心动"))
    }
}
