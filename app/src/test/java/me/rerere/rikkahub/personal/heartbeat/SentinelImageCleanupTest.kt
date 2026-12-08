package me.rerere.rikkahub.personal.heartbeat

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SentinelImageCleanupTest {
    @Test
    fun cleanupRunsOnceAfterReferencesAndFilesAreHandled() = runBlocking {
        var complete = false
        var referenceCleanups = 0
        var fileCleanups = 0
        val updated = runLegacySentinelImageCleanupOnce(
            isComplete = { complete },
            cleanReferences = { referenceCleanups++ },
            deleteFiles = { fileCleanups++; true },
            markComplete = { complete = true; true },
        )
        val retried = runLegacySentinelImageCleanupOnce(
            isComplete = { complete },
            cleanReferences = { referenceCleanups++ },
            deleteFiles = { fileCleanups++; true },
            markComplete = { complete = true; true },
        )

        assertTrue(updated)
        assertFalse(retried)
        assertTrue(complete)
        assertEquals(1, referenceCleanups)
        assertEquals(1, fileCleanups)
    }

    @Test
    fun failedFileDeletionDoesNotPersistCompletionMarker() = runBlocking {
        var complete = false
        val updated = runLegacySentinelImageCleanupOnce(
            isComplete = { complete },
            cleanReferences = {},
            deleteFiles = { false },
            markComplete = { complete = true; true },
        )

        assertFalse(updated)
        assertFalse(complete)
    }

    @Test
    fun deletesOnlySentinelPrefixedFilesFromTheSharedImageFolder() = runBlocking {
        val images = Files.createTempDirectory("sentinel-image-cleanup").toFile()
        try {
            val sentinel = images.resolve("sentinel-old.jpg").apply { writeText("old") }
            val unrelated = images.resolve("chat-photo.jpg").apply { writeText("keep") }
            val nested = images.resolve("sentinel-directory").apply { mkdir() }

            assertTrue(deleteLegacySentinelFiles(images))

            assertFalse(sentinel.exists())
            assertTrue(unrelated.exists())
            assertTrue(nested.exists())
        } finally {
            images.deleteRecursively()
        }
    }

    @Test
    fun databaseMigrationRemovesLegacyReferencesAndLeavesNewPrivateEvidenceAlone() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                createdAt = LocalDateTime(2026, 12, 8, 9, 0),
                parts = listOf(
                    UIMessagePart.Text("Observed."),
                    UIMessagePart.Image("file:///data/user/0/app/files/images/sentinel-old.jpg"),
                    UIMessagePart.Image("file:///data/user/0/app/files/sentinel_captures/sentinel-new.jpg"),
                ),
            ),
        )
        val original = MessageNodeEntity(
            id = "node",
            conversationId = "conversation",
            nodeIndex = 0,
            messages = JsonInstant.encodeToString(messages),
            selectIndex = 0,
        )

        val migrated = checkNotNull(sanitizeLegacySentinelMessageNode(original))
        val migratedMessages = JsonInstant.decodeFromString<List<UIMessage>>(migrated.messages)

        assertFalse(migrated.messages.contains("/images/sentinel-old.jpg"))
        assertTrue(migrated.messages.contains("/sentinel_captures/sentinel-new.jpg"))
        assertNull(sanitizeLegacySentinelMessageNode(migrated))
        assertEquals(messages.single().id, migratedMessages.single().id)
    }
}
