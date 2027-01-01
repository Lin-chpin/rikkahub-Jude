package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CompressionUndoTest {
    @Test fun partialRollingCompressionPreservesOldCoverageAndUndoOrder() {
        val old = compress(base(), "first", 1)
        val loaded = old.copy(
            hasUnloadedCompressedNodes = true, unloadedCompressedNodeCount = 1,
            storedNodeOrder = old.messageNodes.map { it.id }, messageNodes = old.messageNodes.drop(1),
        )
        val next = checkNotNull(loaded.withCompressionResultIfBaseUnchanged(
            old.compressedSummary, old.compressedMessageNodeIds, "second",
            setOf(loaded.messageNodes.first().id), null,
            expectedSummaryStateJson = old.compressedSummaryStateJson,
        ))
        assertEquals(old.messageNodes.take(2).map { it.id }.toSet(), next.compressionContextNodeIds)
        assertEquals(old.messageNodes.takeLast(1), next.visibleMessageNodes)
        val restored = next.copy(messageNodes = old.messageNodes, hasUnloadedCompressedNodes = false,
            unloadedCompressedNodeCount = 0)
        assertEquals(old.compressedMessageNodeIds, restored.undoLastCompression()?.compressedMessageNodeIds)
        assertNull(restored.copy(messageNodes = old.messageNodes.reversed()).undoLastCompression())
    }

    private fun node(text: String) = MessageNode.of(UIMessage.user(text))
    private fun base(): Conversation = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(node("first"), node("second"), node("latest")),
    )

    private fun compress(base: Conversation, text: String, count: Int): Conversation =
        requireNotNull(base.withCompressionResultIfBaseUnchanged(
            expectedSummary = base.compressedSummary,
            expectedCompressedNodeIds = base.activeCompressedMessageNodeIds,
            expectedSummaryStateJson = base.compressedSummaryStateJson,
            newSummary = text,
            newSummaryStateJson = "state:$text",
            nodeIdsToCompress = base.messageNodes.take(count).mapTo(mutableSetOf()) { it.id },
            newAutoCompressConfig = null,
            expectedTimeMode = base.compressionTimeMode,
        ))

    @Test
    fun restoresOnlyTheLastCompressionAfterRestartAndKeepsNewMessagesAndSettings() {
        val original = base()
        val first = compress(original, "summary1", 1)
        val second = compress(first, "summary2", 2)
        val appended = second.copy(
            messageNodes = second.messageNodes + node("new after compression"),
            compressionTimeMode = CompressionTimeMode.STORY_TIME,
            autoCompressConfig = AutoCompressConfig(triggerTokens = 500_000),
        )
        val restored = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(appended))
        val undone = requireNotNull(restored.undoLastCompression())
        assertEquals("summary1", undone.compressedSummary)
        assertEquals("state:summary1", undone.compressedSummaryStateJson)
        assertEquals(first.compressedMessageNodeIds, undone.compressedMessageNodeIds)
        assertEquals(appended.messageNodes, undone.messageNodes)
        assertEquals(CompressionTimeMode.STORY_TIME, undone.compressionTimeMode)
        assertEquals(appended.autoCompressConfig, undone.autoCompressConfig)
        assertFalse(undone.canUndoCompression)
        assertNull(undone.undoLastCompression())
    }

    @Test
    fun undoFirstCompressionRestoresRawHistoryAndLegacyUsersHaveNoSyntheticSnapshot() {
        val original = base()
        assertNull(original.undoLastCompression())
        assertEquals(original, compress(original, "summary", 2).undoLastCompression())
        val legacy = original.copy(compressedSummary = "legacy", compressedMessageNodeIds = setOf(original.messageNodes.first().id))
        assertNull(legacy.compressionUndoSnapshot)
        assertFalse(legacy.canUndoCompression)
        val fields = JsonInstant.parseToJsonElement(JsonInstant.encodeToString(legacy)).jsonObject
        val oldJson = JsonObject(fields - setOf("compressionTimeMode", "compressionTimeModeConfirmed", "compressionUndoSnapshot")).toString()
        val oldBackup = JsonInstant.decodeFromString<Conversation>(oldJson)
        assertEquals(CompressionTimeMode.REAL_TIME, oldBackup.compressionTimeMode)
        assertTrue(oldBackup.compressionTimeModeConfirmed)
        assertNull(oldBackup.undoLastCompression())
    }

    @Test
    fun rejectsEditedDeletedReorderedOrDifferentSelectedSourceMessagesAndChangedSummary() {
        val result = compress(base(), "summary", 2)
        val first = result.messageNodes.first()
        val edited = first.copy(messages = listOf(first.currentMessage.copy(parts = listOf(me.rerere.ai.ui.UIMessagePart.Text("edited")))))
        assertNull(result.copy(messageNodes = listOf(edited) + result.messageNodes.drop(1)).undoLastCompression())
        assertNull(result.copy(messageNodes = result.messageNodes.drop(1)).undoLastCompression())
        assertNull(result.copy(messageNodes = listOf(result.messageNodes[1], first, result.messageNodes[2])).undoLastCompression())
        val alternate = first.copy(messages = first.messages + UIMessage.user("alternative"), selectIndex = 1)
        assertNull(result.copy(messageNodes = listOf(alternate) + result.messageNodes.drop(1)).undoLastCompression())
        assertNull(result.copy(compressedSummary = "manual edit").undoLastCompression())
        assertNull(result.copy(compressedSummaryStateJson = "new epoch").undoLastCompression())
    }

    @Test
    fun failedOrRacingCompressionKeepsPreviousUndoAndModeChangesRejectStaleResult() {
        val first = compress(base(), "first", 1)
        assertNotNull(first.compressionUndoSnapshot)
        assertNull(first.withCompressionResultIfBaseUnchanged(
            expectedSummary = "outdated", expectedCompressedNodeIds = first.compressedMessageNodeIds,
            newSummary = "failed", nodeIdsToCompress = setOf(first.messageNodes[1].id), newAutoCompressConfig = null,
        ))
        assertNull(first.withCompressionResultIfBaseUnchanged(
            expectedSummary = first.compressedSummary, expectedCompressedNodeIds = first.compressedMessageNodeIds,
            expectedSummaryStateJson = first.compressedSummaryStateJson,
            newSummary = "failed", nodeIdsToCompress = setOf(first.messageNodes[1].id), newAutoCompressConfig = null,
            expectedTimeMode = CompressionTimeMode.STORY_TIME,
        ))
        assertTrue(first.canUndoCompression)
        assertNotNull(first.undoLastCompression())
    }

    @Test
    fun deduplicationCanUndoItsSummaryWithoutChangingCoverage() {
        val first = compress(base(), "before dedupe", 1)
        val cleaned = first.copy(compressedSummary = "after dedupe", compressedSummaryStateJson = "clean state")
            .withCompressionUndoSnapshotFrom(first)
        val undone = requireNotNull(cleaned.undoLastCompression())
        assertEquals(first.copy(compressionUndoSnapshot = null), undone)
        assertEquals(first.compressedMessageNodeIds, undone.compressedMessageNodeIds)
    }
}
