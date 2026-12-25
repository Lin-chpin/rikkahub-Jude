package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.ai.tools.newEmergentMemoryEntry
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CompressionMemoryUndoChange
import me.rerere.rikkahub.data.model.CompressionUndoSnapshot
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.canUndoCompression
import me.rerere.rikkahub.data.model.undoLastCompression
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CompressionUndoSnapshotTest {
    private val after = newEmergentMemoryEntry("海边", listOf("海岸", "灯塔"), "去过灯塔")
    private val book = Lorebook(name = "浮现记忆", entries = listOf(after))
    private val assistant = Assistant(lorebookIds = setOf(book.id))
    private val settings = Settings(assistants = listOf(assistant), lorebooks = listOf(book))
    private val insert = CompressionMemoryUndoChange.Emergent(
        book.id, after.id, true, assistant.id, null, null, after,
        createdBookWithoutEntries = book.copy(entries = emptyList()),
    )

    @Test fun snapshotRoundTripsBothKindsAndDecodesOldJsonWithoutChanges() {
        val long = CompressionMemoryUndoChange.LongTerm(Uuid.random().toString(), 3, "旧称呼", "新称呼")
        val snapshot = CompressionUndoSnapshot(
            null, null, emptySet(), "摘要", null, emptySet(), emptyMap(), listOf(long, insert),
        )
        val encoded = JsonInstant.encodeToString(snapshot)
        assertEquals(snapshot, JsonInstant.decodeFromString<CompressionUndoSnapshot>(encoded))
        val old = JsonObject(JsonInstant.parseToJsonElement(encoded).jsonObject - "memoryChanges").toString()
        assertEquals(emptyList<CompressionMemoryUndoChange>(), JsonInstant.decodeFromString<CompressionUndoSnapshot>(old).memoryChanges)
    }

    @Test fun rollbackRestoresUpdatesRemovesInsertsAndUnbindsAnEmptyCreatedBook() {
        val before = after.copy(content = "准备去灯塔")
        val second = newEmergentMemoryEntry("散步", listOf("夜游", "沙滩"), "沙滩散步")
        val withTwo = settings.copy(lorebooks = listOf(book.copy(entries = listOf(after, second))))
        val (restored, removed) = withTwo.rollbackEventMemory(insert.copy(createdLorebook = false, beforeEntry = before), true)
        assertFalse(removed)
        assertEquals(listOf(before, second), restored.lorebooks.single().entries)

        val (withOther, removedSharedBook) = withTwo.rollbackEventMemory(insert, true)
        assertFalse(removedSharedBook)
        assertEquals(listOf(second), withOther.lorebooks.single().entries)
        val (withoutBook, removedEmptyBook) = settings.rollbackEventMemory(insert, true)
        assertTrue(removedEmptyBook)
        assertTrue(withoutBook.lorebooks.isEmpty())
        assertTrue(withoutBook.assistants.single().lorebookIds.isEmpty())
    }

    @Test fun manualChangesAreNeverOverwrittenByRollback() {
        val modified = settings.copy(lorebooks = listOf(book.copy(entries = listOf(after.copy(name = "手动改过")))))
        val (result, removed) = modified.rollbackEventMemory(insert, true)
        assertSame(modified, result)
        assertFalse(removed)
    }

    @Test fun preservesManuallyRenamedOrReboundBooksButRemovesTheAutomaticEntry() {
        val renamed = settings.copy(lorebooks = listOf(book.copy(name = "自己改的名字")))
        val extraAssistant = Assistant(lorebookIds = setOf(book.id))
        val extraBinding = settings.copy(assistants = settings.assistants + extraAssistant)
        for ((source, conversationBindingsUnchanged) in listOf(renamed to true, extraBinding to true, settings to false)) {
            val (result, removed) = source.rollbackEventMemory(insert, conversationBindingsUnchanged)
            assertFalse(removed)
            assertEquals(source.lorebooks.single().copy(entries = emptyList()), result.lorebooks.single())
            assertEquals(source.assistants, result.assistants)
        }
    }

    @Test fun revertedSummaryKeepsTheMemoryJournalAvailableForRetryAcrossRestart() {
        val snapshot = CompressionUndoSnapshot(
            "之前", null, emptySet(), "压缩后", null, emptySet(), emptyMap(), listOf(insert),
        )
        val original = Conversation(
            assistantId = assistant.id, messageNodes = emptyList(),
            compressedSummary = "压缩后", compressionUndoSnapshot = snapshot,
        )
        val reverted = checkNotNull(original.undoLastCompression())
        assertEquals("之前", reverted.compressedSummary)
        assertTrue(reverted.compressionUndoSnapshot?.memoryRollbackPending == true)
        val reloaded = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(reverted))
        assertTrue(reloaded.canUndoCompression)
        assertEquals(listOf(insert), reloaded.compressionUndoSnapshot?.memoryChanges)
        assertEquals(reloaded, reloaded.undoLastCompression())
    }
}
