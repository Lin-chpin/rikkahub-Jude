package me.rerere.rikkahub.service

import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.ui.components.message.groupMessageParts
import me.rerere.rikkahub.ui.components.message.projectStickers
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

internal fun UIMessage.bindStickers(
    library: List<Sticker>,
    used: MutableSet<String>,
    previous: UIMessage? = null,
    semantic: Map<String, Set<String>> = emptyMap(),
    random: Random = Random.Default,
): UIMessage = runBlocking {
    val bound = bindStickerMessages(listOf(this@bindStickers), library, previous, random) { semantic }[this@bindStickers]
        ?: return@runBlocking this@bindStickers
    bound.annotations.drop(annotations.size).filterIsInstance<UIMessageAnnotation.Sticker>().mapTo(used) { it.stickerId }
    bound
}

class StickerBindingTest {
    @Test fun oldestFortyPercentRotateAcrossRoundsWithoutFixedOrder() {
        var library = List(12) { i ->
            Sticker(url = "https://img.test/$i", description = if (i == 0) "开心" else "高兴$i", lastUsedAt = i.toLong())
        }
        val random = Random(2612)
        val picks = mutableListOf<String>()
        val reply = UIMessage.assistant("[表情:开心]")
        repeat(120) { round ->
            val selected = mutableSetOf<String>()
            reply.bindStickers(library, selected, random = random)
            val id = selected.single()
            assertTrue(id in library.sortedBy { it.lastUsedAt }.take(5).map { it.id })
            picks += id
            library = library.map { if (it.id == id) it.copy(lastUsedAt = 100L + round) else it }
        }
        assertEquals(library.map { it.id }.toSet(), picks.toSet())
        assertNotEquals(picks.take(12), picks.drop(12).take(12))
        assertTrue(picks.zipWithNext().none { (a, b) -> a == b })
    }

    @Test fun threeOldestParticipateEvenWhenFortyPercentIsLessThanThree() {
        val library = List(4) { Sticker(url = "$it", description = "委屈", lastUsedAt = it.toLong()) }
        val random = Random(7)
        val reply = UIMessage.assistant("[表情:委屈]")
        val seen = mutableSetOf<String>()
        repeat(30) { reply.bindStickers(library, seen, random = random) }
        assertEquals(library.take(3).map { it.id }.toSet(), seen)
    }

    @Test fun semanticResultsJoinBeforeDrawingAndCannotBypassFilters() = runBlocking {
        val exact = Sticker(url = "a", description = "开心")
        val synonym = Sticker(url = "b", description = "高兴")
        val extra = Sticker(url = "c", description = "阳光灿烂")
        val library = listOf(exact, synonym, extra, Sticker(url = "d", description = "不开心"),
            Sticker(url = "e", description = "开心", enabled = false))
        val reply = UIMessage.assistant("[表情:开心]".repeat(3))
        var calls = 0
        val result = bindStickerMessages(listOf(reply), library, null, Random(1)) { queries ->
            calls++
            assertEquals(setOf("开心"), queries)
            mapOf("开心" to library.mapTo(hashSetOf()) { it.id })
        }.getValue(reply)
        assertEquals(1, calls)
        assertEquals(setOf(exact.id, synonym.id, extra.id),
            result.annotations.filterIsInstance<UIMessageAnnotation.Sticker>().map { it.stickerId }.toSet())
        val enough = library + Sticker(url = "f", description = "快乐")
        val local = bindStickerMessages(listOf(reply), enough, null) { error("unnecessary embedding") }
        assertEquals(3, local.getValue(reply).annotations.size)
    }

    @Test fun earlierReplyCannotForceDuplicatesWithinTheNextMessage() = runBlocking {
        val library = listOf(Sticker(url = "a", description = "开心"), Sticker(url = "b", description = "高兴"))
        val first = UIMessage.assistant("[表情:开心]")
        val second = UIMessage.assistant("[表情:开心][表情:开心]")
        val random = Random(27)
        repeat(20) {
            val result = bindStickerMessages(listOf(first, second), library, null, random) { emptyMap() }
            val initial = result.getValue(first).annotations.filterIsInstance<UIMessageAnnotation.Sticker>().single()
            val next = result.getValue(second).annotations.filterIsInstance<UIMessageAnnotation.Sticker>()
            assertNotEquals(initial.stickerId, next.first().stickerId)
            assertEquals(library.map { it.id }.toSet(), next.map { it.stickerId }.toSet())
        }
    }

    @Test fun oldAndAlreadyBoundLabelsNeverTriggerEmbedding() = runBlocking {
        val item = Sticker(url = "a", description = "开心")
        val old = UIMessage.assistant("[表情:开心][表情:海边]").bindStickers(listOf(item), mutableSetOf())
        assertTrue(bindStickerMessages(listOf(old), listOf(item), old) { error("old tag") }.isEmpty())
    }

    @Test fun concreteSceneKeepsExactMatchPriority() {
        val recent = Sticker(url = "https://img.test/recent", description = "害羞脸", lastUsedAt = 80)
        val older = Sticker(url = "https://img.test/older", description = "害羞", lastUsedAt = 5)
        val exact = Sticker(url = "https://img.test/exact", description = "害羞脸红", lastUsedAt = 100)
        val reply = UIMessage.assistant("[表情:害羞脸红]")
        val used = mutableSetOf<String>()
        reply.bindStickers(listOf(recent, older), used)
        assertEquals(listOf(recent, older), localStickerMatches("害羞脸红", listOf(recent, older)))
        assertTrue(used.single() in setOf(recent.id, older.id))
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
        assertEquals(setOf(recent.url, older.url), segments.mapNotNull { it.url }.toSet())
        val choices = bound.annotations.filterIsInstance<UIMessageAnnotation.Sticker>()
        assertEquals(listOf("前", choices[0].url, "中", choices[1].url, "后"), segments.map { it.url ?: it.text })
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
