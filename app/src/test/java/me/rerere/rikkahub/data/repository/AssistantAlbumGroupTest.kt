package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.dao.AssistantAlbumMessageRow
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.uuid.Uuid

class AssistantAlbumGroupTest {
    private val firstAssistant = Uuid.random()
    private val secondAssistant = Uuid.random()

    @Test
    fun sortsImagesInsideEachAlbumAndAlbumsByTheirLatestImage() {
        val groups = projectAssistantAlbumGroups(listOf(
            row(firstAssistant, "first-old.png", 1),
            row(secondAssistant, "second-new.png", 5),
            row(firstAssistant, "first-new.png", 3),
            row(secondAssistant, "second-old.png", 2),
        ))
        assertEquals(listOf(secondAssistant, firstAssistant), groups.map { it.assistantId })
        assertEquals(listOf("second-new.png", "second-old.png"), groups[0].images.map { it.imageUrl })
        assertEquals(listOf("first-new.png", "first-old.png"), groups[1].images.map { it.imageUrl })
        assertEquals(LocalDateTime(2026, 12, 5, 12, 0), groups[0].latestCreatedAt)
    }

    @Test
    fun emptyCorruptNonAssistantAndSentinelRowsNeverCreateEmptyAlbums() {
        val empty = row(firstAssistant, "unused.png", 1).copy(messages = "[]")
        val corrupt = empty.copy(messages = "broken JSON")
        val invalidOwner = row(firstAssistant, "invalid.png", 1).copy(assistantId = "broken")
        val userImage = row(secondAssistant, "user.png", 1, role = MessageRole.USER)
        val sentinel = row(secondAssistant, "file:///data/files/sentinel_captures/sentinel-1.jpg", 1)
        assertTrue(projectAssistantAlbumGroups(listOf(empty, corrupt, invalidOwner, userImage, sentinel)).isEmpty())
        assertTrue(projectAssistantAlbumGroups(emptyList()).isEmpty())
    }

    @Test
    fun historicalAlbumsNeedNoCurrentAssistantRecordAndKeepTheirOriginalOwnerId() {
        val deletedAssistant = Uuid.random()
        val groups = projectAssistantAlbumGroups(listOf(row(deletedAssistant, "old-assistant.png", 1)))
        assertEquals(deletedAssistant, groups.single().assistantId)
        assertEquals(deletedAssistant, groups.single().images.single().assistantId)
    }

    @Test
    fun allAlbumFlowUsesTheUnfilteredDaoQuery() = runBlocking {
        var allAlbumReads = 0
        val rows = listOf(row(firstAssistant, "first.png", 1), row(secondAssistant, "second.png", 2))
        val dao = Proxy.newProxyInstance(MessageNodeDAO::class.java.classLoader, arrayOf(MessageNodeDAO::class.java)) { _, method, _ ->
            check(method.name == "observeAllAssistantAlbumMessages") { "Unexpected DAO query: ${method.name}" }
            allAlbumReads++
            flowOf(rows)
        } as MessageNodeDAO
        val groups = AssistantAlbumRepository(dao).observeAllAlbumGroups().first()
        assertEquals(1, allAlbumReads)
        assertEquals(listOf(secondAssistant, firstAssistant), groups.map { it.assistantId })
    }

    private fun row(owner: Uuid, url: String, day: Int, role: MessageRole = MessageRole.ASSISTANT) = AssistantAlbumMessageRow(
        nodeId = Uuid.random().toString(),
        conversationId = Uuid.random().toString(),
        assistantId = owner.toString(),
        conversationTitle = "conversation",
        messages = JsonInstant.encodeToString(listOf(UIMessage(
            role = role,
            createdAt = LocalDateTime(2026, 12, day, 12, 0),
            parts = listOf(UIMessagePart.Image(url)),
        ))),
    )
}
