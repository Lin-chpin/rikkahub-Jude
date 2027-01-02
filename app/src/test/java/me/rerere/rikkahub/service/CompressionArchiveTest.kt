package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.CompressionMemoryUndoChange
import org.junit.Assert.*
import org.junit.Test

class CompressionArchiveTest {
    private val change = CompressionMemoryUndoChange.LongTerm("owner", 1, null, "event")

    @Test fun failedArchiveOrStaleSummaryRollsBackAndPreservesFailure() = runBlocking {
        for (cancel in listOf(true, false)) {
            val failure = if (cancel) object : CancellationException() {} else object : IllegalStateException() {}
            var reverted = false
            val result = runCatching {
                commitCompressionArchive(
                    write = { it.add(change); if (cancel) throw failure },
                    rollback = { reverted = it == listOf(change) },
                    persist = { assertFalse(cancel); throw failure },
                )
            }
            assertSame(failure, result.exceptionOrNull())
            assertTrue(reverted)
        }
    }

    @Test fun snapshotContainsCommittedMemory() = runBlocking {
        val result = commitCompressionArchive(
            write = { it.add(change) },
            rollback = { fail() },
            persist = { assertEquals(listOf(change), it) },
        )
        assertEquals(listOf(change), result)
    }
}
