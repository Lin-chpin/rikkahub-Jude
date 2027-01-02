package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.PersistedConversationNodes
import me.rerere.rikkahub.data.repository.storedNodeIndex
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationSessionTest {
    @Test fun cancellingCompressionKeepsGenerationAliveAndClearsOnlyItsOwnDialog() = runBlocking {
        val session = session(conversation("automatic"))
        val first = async {
            session.runAutoCompression(CompressionSource.PRE_SEND_AUTO, 150001, 150000) { awaitCancellation() }
        }
        val old = session.autoCompressionProgress.first { it != null }!!
        val next = async {
            session.runAutoCompression(CompressionSource.MID_TURN_AUTO, 151289, 150000) { awaitCancellation() }
        }
        val current = session.autoCompressionProgress.first { it != null && it !== old }!!
        assertEquals(151289L, current.estimatedTokens)
        assertEquals(150000, current.triggerTokens)
        old.cancel()
        assertTrue(first.await().isSuccess)
        assertSame(current, session.autoCompressionProgress.value)
        current.cancel()
        assertTrue(next.await().isSuccess)
        assertNull(session.autoCompressionProgress.value)
        val failure = IllegalStateException()
        assertSame(failure, session.runAutoCompression(CompressionSource.PRE_SEND_AUTO, 150001, 150000) {
            Result.failure(failure)
        }.exceptionOrNull())
        assertNull(session.autoCompressionProgress.value)
        val parent = launch {
            session.runAutoCompression(CompressionSource.PRE_SEND_AUTO, 150001, 150000) { awaitCancellation() }
        }
        session.autoCompressionProgress.first { it != null }
        parent.cancel()
        parent.join()
        assertTrue(parent.isCancelled)
        assertNull(session.autoCompressionProgress.value)
    }

    @Test fun partialHistoryRetainsCoverageAndCountsHiddenRowsForTailWrites() {
        val hidden = List(25) { Uuid.random() }.toSet()
        val visible = UIMessage.user("visible").toMessageNode()
        val partial = conversation("partial").copy(
            messageNodes = listOf(visible), compressedMessageNodeIds = hidden,
            hasUnloadedCompressedNodes = true, unloadedCompressedNodeCount = hidden.size,
        )
        val updated = partial.copy(messageNodes = partial.messageNodes + UIMessage.user("next").toMessageNode())
        assertEquals(26, updated.storedNodeIndex(updated.messageNodes.lastIndex))
        assertEquals(hidden, updated.normalizeCompressionState().compressionContextNodeIds)
        assertEquals(2, updated.visibleMessageNodes.size)
        assertEquals(1, conversation("normal").storedNodeIndex(1))
    }

    @Test fun undoWaitingForPersistenceRejectsAReplyRegisteredBeforeTheMutation() = runBlocking {
        val node = UIMessage.user("past").toMessageNode()
        val original = conversation("undo").copy(messageNodes = listOf(node))
        val compressed = requireNotNull(original.withCompressionResultIfBaseUnchanged(
            expectedSummary = null, expectedCompressedNodeIds = emptySet(), newSummary = "summary",
            nodeIdsToCompress = setOf(node.id), newAutoCompressConfig = null))
        val session = session(compressed)
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocker = launch(start = CoroutineStart.UNDISPATCHED) {
            session.withPersistence { holding.complete(Unit); release.await() }
        }
        holding.await()
        val undo = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                session.withPersistence {
                    session.updateState { session.undoCompressionState(it, "busy", "unavailable") }
                }
            }
        }
        val replyStarted = CompletableDeferred<Unit>()
        val finishReply = CompletableDeferred<Unit>()
        val reply = launch(start = CoroutineStart.LAZY) {
            withContext(NonCancellable) { replyStarted.complete(Unit); finishReply.await() }
        }
        session.setJob(reply)
        try {
            replyStarted.await()
            reply.cancel()
            assertFalse(reply.isActive)
            assertFalse(reply.isCompleted)
            release.complete(Unit)
            blocker.join()
            val result = undo.await()
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertEquals("busy", result.exceptionOrNull()?.message)
            assertSame(compressed, session.state.value)
            assertSame(compressed.compressionUndoSnapshot, session.state.value.compressionUndoSnapshot)
        } finally {
            release.complete(Unit)
            finishReply.complete(Unit)
            reply.cancel()
            reply.join()
            session.cleanup()
        }
    }

    @Test fun appendRequiresADurablePrefixAndFailedAppendRestoresOnlyItsOwnSnapshot() {
        val stored = conversation("stored").copy(messageNodes = listOf(UIMessage.user("old").toMessageNode()))
        val session = session(stored)
        assertNull(session.persistedNodesOf(stored))
        val baseline = PersistedConversationNodes(stored.messageNodes, Any())
        session.recordPersistedNodes(baseline)
        assertSame(baseline, session.persistedNodesOf(stored.copy(title = "metadata edit")))

        val next = UIMessage.user("new").toMessageNode()
        val appended = session.updateState { it.copy(messageNodes = it.messageNodes + next) }
        assertNull(session.persistedNodesOf(appended))
        session.rollbackUncommittedState(appended, stored)
        assertSame(stored, session.state.value)

        val retry = session.updateState { it.copy(messageNodes = it.messageNodes + next) }
        val newer = session.updateState { it.copy(title = "newer") }
        session.rollbackUncommittedState(retry, stored)
        assertSame(newer, session.state.value)
    }

    @Test fun lateCallbacksCannotInitializeOrReviveASessionAndFailedLoadsCanRetry() = runBlocking {
        val session = session(conversation("placeholder"))
        val loaded = conversation("stored")
        assertThrows(IllegalStateException::class.java) {
            runBlocking { session.initializeState { error("read failure") } }
        }
        session.updateInitializedState { it.copy(title = "late callback") }
        assertEquals("placeholder", session.state.value.title)
        assertEquals(loaded, session.initializeState { loaded })
        session.markDeleted()
        session.updateInitializedState { it.copy(title = "deleted callback") }
        assertEquals(loaded, session.state.value)
        session.restoreState(loaded)
        session.updateInitializedState { it.copy(title = "restored") }
        assertEquals("restored", session.state.value.title)
    }

    @Test fun concurrentFieldMutationsPreserveBothWriters() = runBlocking {
        val session = session(conversation("0"))
        val title = async(Dispatchers.Default) {
            repeat(100) { session.updateState { it.copy(title = (it.title.toInt() + 1).toString()) } }
        }
        val suggestions = async(Dispatchers.Default) {
            repeat(100) { index -> session.updateState { it.copy(chatSuggestions = it.chatSuggestions + "$index") } }
        }
        title.await()
        suggestions.await()
        assertEquals("100", session.state.value.title)
        assertEquals(100, session.state.value.chatSuggestions.size)
    }

    @Test fun queuedPersistenceReadsLatestAndAnOlderCommitDoesNotPublishBackwards() = runBlocking {
        val session = session(conversation("original"))
        val writing = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        val snapshots = mutableListOf<Conversation>()
        val first = async {
            session.withPersistence {
                val snapshot = session.updateState { it.copy(title = "title") }
                writing.complete(Unit)
                finishWrite.await()
                snapshots += snapshot
            }
        }
        writing.await()
        session.updateState { it.copy(chatSuggestions = listOf("new stream state")) }
        val second = async {
            session.withPersistence { snapshots += session.state.value }
        }
        yield()
        finishWrite.complete(Unit)
        first.await()
        second.await()
        assertEquals(listOf("new stream state"), snapshots.last().chatSuggestions)
        assertEquals("title", session.state.value.title)
        assertEquals(snapshots.last(), session.state.value)
    }

    @Test fun deletionRejectsLateUpdates() {
        val session = session(conversation("kept"))
        session.markDeleted()
        assertThrows(IllegalStateException::class.java) { session.updateState { it.copy(title = "late") } }
        assertEquals("kept", session.state.value.title)
    }

    @Test fun aReplacedOrCancelledGenerationCannotPublishLateFrames() = runBlocking {
        val session = session(conversation("kept"))
        val old = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        session.setJob(old)
        yield()
        val replacement = launch(start = CoroutineStart.LAZY) { awaitCancellation() }
        session.setJob(replacement)
        session.updateGenerationState(old, allowCancelled = true) { it.copy(title = "old frame") }
        assertEquals("kept", session.state.value.title)
        replacement.cancel()
        session.updateGenerationState(replacement) { it.copy(title = "cancelled frame") }
        assertEquals("kept", session.state.value.title)
        replacement.join()
        old.join()
        session.cleanup()
    }

    @Test fun replacementIsInstalledBeforeStartingAndOldCompletionCannotClearIt() = runBlocking {
        val session = session(conversation("call"))
        val releaseOld = CompletableDeferred<Unit>()
        val old = launch(start = CoroutineStart.LAZY) {
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { releaseOld.await() } }
        }
        session.setJob(old)
        yield()
        val replacement = launch(start = CoroutineStart.LAZY) {
            assertSame(coroutineContext[Job], session.getJob())
            awaitCancellation()
        }
        session.setJob(replacement)
        releaseOld.complete(Unit)
        old.join()
        assertSame(replacement, session.getJob())
        replacement.cancel()
        replacement.join()
        session.cleanup()
    }

    @Test
    fun sessionStateIsLoadedOnlyOnce() = runBlocking {
        val initial = conversation("initial")
        val loaded = conversation("loaded")
        val session = session(initial)
        var loadCount = 0

        val first = session.initializeState {
            loadCount += 1
            loaded
        }
        val second = session.initializeState {
            loadCount += 1
            conversation("should not load")
        }

        assertEquals(1, loadCount)
        assertEquals(loaded, first)
        assertEquals(loaded, second)
        assertEquals(loaded, session.state.value)
    }

    @Test
    fun liveStateUpdateWinsOverRoomLoadAlreadyInProgress() = runBlocking {
        val initial = conversation("initial")
        val loaded = conversation("room")
        val live = conversation("live")
        val session = session(initial)
        val loadStarted = CompletableDeferred<Unit>()
        val allowLoadToFinish = CompletableDeferred<Unit>()

        val initialization = async {
            session.initializeState {
                loadStarted.complete(Unit)
                allowLoadToFinish.await()
                loaded
            }
        }

        loadStarted.await()
        session.replaceState(live)
        allowLoadToFinish.complete(Unit)

        assertEquals(live, initialization.await())
        assertEquals(live, session.state.value)
    }

    @Test fun idleCallbackCannotEvictAnAcquiredSessionOrItsReplacement() {
        val map = java.util.concurrent.ConcurrentHashMap<Uuid, ConversationSession>()
        val initial = conversation("idle")
        val first = map.acquireSession(initial.id) { session(initial) }
        first.release()
        val held = map.acquireSession(initial.id) { error("already registered") }
        assertTrue(held === first)
        assertFalse(map.evictIdle(first))
        held.release()
        assertTrue(map.evictIdle(first))
        val next = map.acquireSession(initial.id) { session(initial) }
        next.release()
        assertFalse(map.evictIdle(first))
        assertTrue(map.evictIdle(next))
    }

    private fun session(initial: Conversation) = ConversationSession(
        id = initial.id,
        initial = initial,
        scope = CoroutineScope(SupervisorJob()),
        onIdle = {},
    )

    private fun conversation(title: String) = Conversation.ofId(
        id = Uuid.random(),
        assistantId = Uuid.random(),
    ).copy(title = title)
}
