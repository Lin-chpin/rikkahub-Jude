package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.ui.components.message.groupMessageParts
import me.rerere.rikkahub.ui.components.message.projectStickers
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class StickerBindingTest {
    @Test fun slightlyDifferentStrongLocalMatchesRotateButAnExactMatchWins() {
        val recent = Sticker(url = "https://img.test/recent", description = "害羞脸", lastUsedAt = 80)
        val older = Sticker(url = "https://img.test/older", description = "害羞", lastUsedAt = 5)
        val exact = Sticker(url = "https://img.test/exact", description = "害羞脸红", lastUsedAt = 100)
        val reply = UIMessage.assistant("[表情:害羞脸红]")
        val used = mutableSetOf<String>()
        reply.bindStickers(listOf(recent, older), used)
        assertEquals(setOf(older.id), used)
        used.clear()
        reply.bindStickers(listOf(recent, older, exact), used)
        assertEquals(setOf(exact.id), used)
    }
    @Test fun manualSelectionKeepsExactImageWithoutSendingImageParts() {
        val chosen = Sticker(url = "https://img.test/selected", description = "开心", enabled = false)
        val sent = UIMessage.user("").withUserStickers(listOf(chosen))
        val restored = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(sent))
        assertEquals(UIMessage.user("[表情:开心]").parts, restored.parts)
        assertEquals(me.rerere.ai.core.MessageRole.USER, restored.role)
        val binding = restored.annotations.single() as me.rerere.ai.ui.UIMessageAnnotation.Sticker
        assertEquals(chosen.id, binding.stickerId)
        val segments = projectStickers(restored.parts.groupMessageParts(), restored.annotations)
        assertEquals(chosen.url, segments.getValue(0).single().url)
        assertTrue(projectStickers(restored.parts.groupMessageParts(), emptyList()).isEmpty())
    }

    @Test fun manualLongDescriptionsAlwaysProjectAsOneSticker() {
        val item = Sticker(url = "https://img.test/a", description = "猫]\n[表情:狗]" + "好".repeat(120))
        val message = UIMessage.user("").withUserStickers(listOf(item))
        val segments = projectStickers(message.parts.groupMessageParts(), message.annotations)
        assertEquals(item.url, segments.getValue(0).single().url)
    }

    @Test fun previouslyUnmatchedLabelDoesNotTakeTheNewImage() {
        val label = "[表情:握手]"
        val old = UIMessage.assistant(label)
        val message = old.copy(parts = old.parts + me.rerere.ai.ui.UIMessagePart.Text(label))
        val item = Sticker(url = "https://img.test/hand", description = "握手")
        val bound = message.bindStickers(listOf(item), mutableSetOf(), old)
        val result = projectStickers(bound.parts.groupMessageParts(), bound.annotations)
        assertNull(result[0])
        assertEquals(item.url, result.getValue(1).single().url)
    }

    @Test fun continuationPreservesBindingsAndOnlyMatchesAppendedTags() {
        val first = Sticker(url = "https://img.test/a", description = "开心")
        val next = Sticker(url = "https://img.test/b", description = "开心")
        val old = UIMessage.assistant("[表情:开心][表情:难过]").bindStickers(listOf(first), mutableSetOf())
        val continued = old.copy(parts = old.parts + me.rerere.ai.ui.UIMessagePart.Text("然后[表情:开心]"))
        val used = mutableSetOf<String>()
        val bound = continued.bindStickers(listOf(next, first.copy(description = "难过")), used, old)
        assertEquals(setOf(next.id), used)
        assertEquals(old.annotations.first(), bound.annotations.first())
        val projected = projectStickers(bound.parts.groupMessageParts(), bound.annotations)
        assertEquals(listOf(first.url, "[表情:难过]", "然后", next.url), projected.values.flatten().map { it.url ?: it.text })
    }

    @Test fun historyKeepsChoicesAfterLibraryChanges() {
        val recent = Sticker(url = "https://img.test/a", description = "开心大笑", lastUsedAt = 80)
        val older = Sticker(url = "https://img.test/b", description = "开心大笑", lastUsedAt = 5)
        val message = UIMessage.assistant("前[表情:开心]中[表情:开心]后")
        val bound = message.bindStickers(listOf(recent, older), mutableSetOf())
        val restored = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(bound))
        assertEquals(message.parts, restored.parts)
        val segments = projectStickers(restored.parts.groupMessageParts(), restored.annotations).getValue(0)
        assertEquals(listOf("前", older.url, "中", recent.url, "后"), segments.map { it.url ?: it.text })
        assertSame(restored, restored.bindStickers(listOf(recent.copy(url = "https://img.test/new")), mutableSetOf()))
    }

    @Test fun ignoresUserTagsDisabledAndUnrelatedStickers() {
        val sticker = Sticker(url = "https://img.test/1", description = "小猫")
        val label = "[表情:小猫]"
        val user = UIMessage.user(label)
        assertSame(user, user.bindStickers(listOf(sticker), mutableSetOf()))
        val reply = UIMessage.assistant(label)
        assertSame(reply, reply.bindStickers(listOf(sticker.copy(enabled = false), sticker.copy(description = "生气")), mutableSetOf()))
    }
}
