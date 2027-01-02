package me.rerere.rikkahub.data.files

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ManagedFileRestoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val folders = setOf("images", "upload")
    private var marker: String? = null
    private fun restore() = ManagedFileRestore(temp.root, folders, { it == marker }, { marker = null })
    private fun write(root: File, content: String) {
        root.resolve("images").mkdirs()
        root.resolve("images/photo").writeText(content)
    }

    @Test fun stagingAndIndexFailuresPreserveOriginals() = runBlocking {
        write(temp.root, "original")
        for (step in 0..2) {
            val failure = runCatching {
                restore().replace(settings = "imported", applySettings = { fail() }, stage = {
                    write(it, "new")
                    if (step == 0) error("disk full")
                    if (step == 1) throw CancellationException()
                }) { error("index transaction") }
            }.exceptionOrNull()
            assertTrue(if (step == 1) failure is CancellationException else failure is IllegalStateException)
            assertEquals("original", temp.root.resolve("images/photo").readText())
            assertFalse(temp.root.resolve("upload").exists())
        }
        restore().replace({ write(it, "new") }, "imported", { assertEquals("imported", it) }) { marker = it }
        assertEquals("new", temp.root.resolve("images/photo").readText())
        assertNull(marker)
    }

    @Test fun settingsFailureAfterRoomCommitIsRecoverable() = runBlocking {
        write(temp.root, "original")
        val failure = runCatching {
            restore().replace({ write(it, "new") }, "imported", { error("settings interrupted") }) { marker = it }
        }
        assertTrue(failure.isFailure)
        assertEquals("original", temp.root.resolve(".managed-restore/old/images/photo").readText())
        var restored = ""
        restore().recover { restored = it }
        assertEquals("imported", restored)
        assertEquals("new", temp.root.resolve("images/photo").readText())
        assertNull(marker)
    }

    @Test fun restartResolvesPartialSwapFromTransactionMarker() = runBlocking {
        for (committed in listOf(false, true)) {
            val pending = temp.root.resolve(".managed-restore")
            write(pending.resolve("old"), "old")
            write(temp.root, "new")
            pending.resolve("new/upload").mkdirs()
            pending.resolve("token").writeText("restore")
            marker = "restore".takeIf { committed }
            pending.resolve("settings").writeText("imported")
            var applied = false
            restore().recover { applied = it == "imported" }
            assertEquals(committed, applied)
            assertEquals(if (committed) "new" else "old", temp.root.resolve("images/photo").readText())
            assertFalse(pending.exists())
        }
    }
}
