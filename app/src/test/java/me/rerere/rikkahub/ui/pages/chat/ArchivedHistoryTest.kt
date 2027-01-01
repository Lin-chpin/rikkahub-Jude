package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchivedHistoryTest {
    private val nodes = List(240) { MessageNode.of(UIMessage.user("body $it")) }
    private val tail = MessageNode.of(UIMessage.user("current"))
    private val byId = nodes.associateBy { it.id }
    private val live = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(tail),
        compressedMessageNodeIds = byId.keys,
        storedNodeOrder = byId.keys.toList() + tail.id,
        hasUnloadedCompressedNodes = true,
        unloadedCompressedNodeCount = nodes.size,
    )

    @Test fun collapsedSearchIgnoresLoadedHistoryAndStaleIndexResults() {
        val full = live.copy(messageNodes = nodes + tail, hasUnloadedCompressedNodes = false)
        val matches = listOf(requireNotNull(nodes.first().preview("body")))
        for (source in listOf(full, live)) {
            assertTrue(source.historyPreviews(full, "body", false, matches).isEmpty())
            assertEquals(listOf(tail.id), source.historyPreviews(full, "current", false, matches).map { it.id })
            assertTrue(source.historyPreviews(live, "body", true, matches).isNotEmpty())
        }
    }

    @Test fun openingAndPrefetchMaintainTheSameAnchorAndDoNotAlterTheSession() = runBlocking {
        val requests = mutableListOf<List<Uuid>>()
        val archive = ArchivedHistory(live) { ids ->
            requests.add(ids)
            ids.map(byId::getValue)
        }
        assertTrue(archive.load(live))
        assertEquals(nodes.takeLast(64).map { it.id }, requests.single())
        val first = archive.project(live).messageNodes
        assertEquals(nodes.takeLast(64) + tail, first)
        val visibleKeys = first.take(3).map { it.id }
        val edge = requireNotNull(archive.boundary(visibleKeys))
        assertTrue(archive.load(live, edge.anchor, edge.direction))
        val next = archive.project(live).messageNodes
        assertEquals(nodes.takeLast(128) + tail, next)
        assertNull(archive.boundary(next.nearVisibleRows(visibleKeys) { it.id }.map { it.id }))
        assertEquals(listOf(tail), live.messageNodes)
        assertTrue(live.needsHistoryForRoute(nodes.last().id))
        assertFalse(archive.project(live).needsHistoryForRoute(nodes.last().id))
    }

    @Test fun coldJumpLoadsBothSidesAndKeepsInterleavedAndNewLiveMessages() = runBlocking {
        val marker = MessageNode.of(UIMessage.user("uncompressed"))
        val mixed = live.copy(
            messageNodes = listOf(marker, tail),
            storedNodeOrder = live.storedNodeOrder.toMutableList().apply { add(120, marker.id) },
        )
        val archive = ArchivedHistory(mixed) { it.map(byId::getValue) }
        assertTrue(archive.load(mixed, nodes[119].id))
        val pending = MessageNode.of(UIMessage.user("new"))
        val page = archive.project(mixed.copy(messageNodes = mixed.messageNodes + pending))
        assertEquals(nodes.subList(87, 120) + marker + nodes.subList(120, 151) + tail + pending, page.messageNodes)
        assertTrue(tail.id in page.unloadedGapsBefore)
        assertEquals(HistoryBoundary(nodes[86].id, -1), archive.boundary(listOf(nodes[87].id)))
        assertEquals(HistoryBoundary(nodes[151].id, 1), archive.boundary(listOf(nodes[150].id)))
        assertFalse(archive.load(mixed, Uuid.random()))
    }

    @Test fun closingCancelsEvenALateNonCancellableFetchAndReopeningStartsEmpty() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val archive = ArchivedHistory(live) { ids ->
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
            ids.map(byId::getValue)
        }
        val task = launch { archive.load(live) }
        started.await()
        task.cancel()
        release.complete(Unit)
        task.join()
        assertTrue(archive.empty)
        assertEquals(listOf(tail), archive.project(live).messageNodes)
        assertTrue(ArchivedHistory(live) { error("unexpected read") }.empty)
    }

    @Test fun fullSessionReadsFromMemoryAndPrefersCurrentEditsAndFavorites() = runBlocking {
        val full = live.copy(
            messageNodes = nodes + tail, hasUnloadedCompressedNodes = false,
            unloadedCompressedNodeCount = 0, storedNodeOrder = emptyList(),
        )
        val archive = ArchivedHistory(full) { error("unexpected read") }
        assertTrue(archive.load(full))
        val changed = nodes.last().copy(messages = listOf(UIMessage.user("edited")), isFavorite = true)
        val updated = full.copy(messageNodes = nodes.dropLast(1) + changed + tail)
        assertEquals(nodes.takeLast(64).dropLast(1) + changed + tail, archive.project(updated).messageNodes)
    }

    @Test fun searchLoadsOnlyCandidatesAndChecksSelectedVariantsWithBatchedFallback() = runBlocking {
        val match = nodes[35]
        val stale = nodes[0].copy(messages = listOf(nodes[0].currentMessage, match.currentMessage))
        val hits = searchArchivedMessages("body 35", byId.keys, { listOf(match.id, stale.id, tail.id) }) {
            assertEquals(listOf(match.id, stale.id), it)
            listOf(match, stale)
        }
        assertEquals(listOf(match.id), hits.map { it.id })
        val batches = mutableListOf<Int>()
        val fallback = searchArchivedMessages("body 35", byId.keys, { null }) {
            batches.add(it.size)
            it.map(byId::getValue)
        }
        assertEquals(listOf(64, 64, 64, 48), batches)
        assertEquals(hits, fallback)
    }
}
