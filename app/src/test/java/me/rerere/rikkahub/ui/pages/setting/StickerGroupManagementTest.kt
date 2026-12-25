package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.model.Sticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class StickerGroupManagementTest {
    private val cat = Sticker(url = "https://img.test/a", description = "猫", group = " 宠物 ", emotionTags = listOf("开心"))
    private val dog = Sticker(url = "https://img.test/b", description = "狗", group = "宠物", enabled = false)
    private val flower = Sticker(url = "https://img.test/c", description = "花", group = " ", lastUsedAt = 123)
    private val items = listOf(cat, dog, flower)

    @Test fun resolvesRegisteredGroupsInOrderFollowedByUniqueLegacyGroups() {
        assertEquals(listOf("空组", "旅行", "宠物"), resolvedStickerGroups(items, listOf(" 空组 ", "旅行", "空组", "")))
    }

    @Test fun createsEmptyGroupsAndRejectsBlankOrExistingNames() {
        val saved = listOf("空组")
        assertEquals(listOf("空组", "宠物", "故事"), createStickerGroup(saved, items, " 故事 "))
        assertNull(createStickerGroup(saved, items, "  "))
        assertNull(createStickerGroup(saved, items, " 空组 "))
        assertNull(createStickerGroup(saved, items, "  宠物 "))
    }

    @Test fun renameKeepsOrderUpdatesAllMembersAndProtectsOtherGroups() {
        val saved = listOf("空组", "宠物", "旅行")
        val (renamed, groups) = checkNotNull(renameStickerGroup(items, saved, "宠物", " 动物 "))
        assertEquals(listOf(cat.copy(group = "动物"), dog.copy(group = "动物"), flower), renamed)
        assertEquals(listOf("空组", "动物", "旅行"), groups)
        assertNull(renameStickerGroup(items, saved, "宠物", " 空组 "))
        assertNull(renameStickerGroup(items, saved, "不存在", "新组"))
        assertNull(renameStickerGroup(items, saved, "宠物", "  "))
    }

    @Test fun deleteGroupDefaultsToKeepingStickersAndCanExplicitlyRemoveThem() {
        val saved = listOf("空组", "宠物")
        assertEquals(
            listOf(cat.copy(group = null), dog.copy(group = null), flower) to listOf("空组"),
            deleteStickerGroup(items, saved, "宠物"),
        )
        assertEquals(
            listOf(flower) to listOf("空组"),
            deleteStickerGroup(items, saved, " 宠物 ", deleteStickers = true),
        )
    }

    @Test fun movesOnlySelectedItemsToExistingUnsortedOrNewGroup() {
        val saved = listOf("空组", "宠物")
        val ids = setOf(cat.id, "removed-id")
        assertEquals(
            listOf(cat.copy(group = "空组"), dog, flower) to saved,
            moveStickersToGroup(items, saved, ids, " 空组 "),
        )
        assertEquals(
            listOf(cat.copy(group = null), dog, flower) to saved,
            moveStickersToGroup(items, saved, ids, null),
        )
        assertEquals(
            listOf(cat.copy(group = "新组"), dog, flower) to (saved + "新组"),
            moveStickersToGroup(items, saved, ids, " 新组 "),
        )
        val (unchanged, groups) = moveStickersToGroup(items, saved, setOf("removed-id"), "不会创建")
        assertSame(items, unchanged)
        assertEquals(saved, groups)
    }
}
