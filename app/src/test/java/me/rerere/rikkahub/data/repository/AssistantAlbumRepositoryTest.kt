package me.rerere.rikkahub.data.repository

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.dao.AssistantAlbumMessageRow
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class AssistantAlbumRepositoryTest {
    private val assistant = Uuid.random()
    private val first = UIMessagePart.Image("file:///first.png")
    private val second = UIMessagePart.Image("file:///second.png")
    private val other = UIMessagePart.Image("file:///other.png")

    @Test
    fun includesOnlyAssistantDirectImagesAndImageToolResultsAcrossVariants() {
        val node = MessageNode(messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(other)),
            assistantMessage(
                UIMessagePart.Tool("search", "search_web", "{}", listOf(other)),
                imageTool(listOf(first)),
                second,
            ),
        ))
        val conversation = Conversation(assistantId = assistant, messageNodes = listOf(node))

        val images = conversation.entries(node)

        assertEquals(listOf(first.url, second.url), images.map { it.imageUrl })
        assertEquals(listOf("generate-1", null), images.map { it.toolCallId })
        assertEquals(listOf(1, 1), images.map { it.variantIndex })
    }

    @Test
    fun excludesLegacyAndPrivateSentinelScreenshotsFromAlbumAndImageStatistics() {
        val legacy = UIMessagePart.Image("file:///data/user/0/app/files/images/sentinel-old.jpg")
        val privateCapture = UIMessagePart.Image("file:///data/user/0/app/files/sentinel_captures/sentinel-new.jpg")
        val regular = UIMessagePart.Image("file:///data/user/0/app/files/images/regular.jpg")
        val node = MessageNode(messages = listOf(
            assistantMessage(
                legacy,
                privateCapture,
                imageTool(listOf(privateCapture, regular, legacy)),
            ),
        ))
        val conversation = Conversation(assistantId = assistant, messageNodes = listOf(node))

        val albumUrls = conversation.entries(node).map { it.imageUrl }
        val imageStatistics = node.messages.flatMap { it.albumLocations() }.map { it.imageUrl }.toSet()

        assertEquals(listOf(regular.url), albumUrls)
        assertEquals(setOf(regular.url), imageStatistics)
    }

    @Test
    fun legacySentinelReferenceCleanupIsIdempotentAndPreservesOtherMessageParts() {
        val screenshot = UIMessagePart.Image("file:///data/user/0/app/files/images/sentinel-old.jpg")
        val regular = UIMessagePart.Image("file:///data/user/0/app/files/images/regular.jpg")
        val original = assistantMessage(
            UIMessagePart.Text("Observed a screen."),
            imageTool(listOf(screenshot)),
            screenshot,
            regular,
        )

        val cleaned = original.withoutLegacySentinelImageReferences()

        assertEquals(
            listOf(
                UIMessagePart.Text("Observed a screen."),
                imageTool(listOf(UIMessagePart.Text("哨兵截图已清理。"))),
                regular,
            ),
            cleaned.parts,
        )
        assertEquals(cleaned, cleaned.withoutLegacySentinelImageReferences())
    }

    @Test
    fun removingOneToolImageKeepsTheOtherAndItsIdentityUntilLastImageIsRemoved() {
        val tool = imageTool(listOf(UIMessagePart.Text("图片已生成。"), first, second))
        val node = MessageNode(messages = listOf(assistantMessage(tool)))
        val conversation = Conversation(assistantId = assistant, messageNodes = listOf(node))
        val images = conversation.entries(node)
        val afterFirst = checkNotNull(conversation.removeAlbumImage(images[0]))
        val updatedNode = afterFirst.messageNodes.single()

        assertEquals(tool.copy(output = listOf(UIMessagePart.Text("图片已生成。"), second)), updatedNode.messages.single().parts.single())
        val survivingImage = afterFirst.entries(updatedNode).single()
        assertEquals(images[1].stableKey, survivingImage.stableKey)
        assertNull(afterFirst.removeAlbumImage(images[1]))
        val afterLast = checkNotNull(afterFirst.removeAlbumImage(survivingImage))
        assertEquals(tool.copy(output = listOf(UIMessagePart.Text("图片已被用户删除。"))),
            afterLast.messageNodes.single().messages.single().parts.single())
    }

    @Test
    fun deletingADirectImageKeepsItsMessageAndOtherParts() {
        val text = UIMessagePart.Text("Caption")
        val node = MessageNode(messages = listOf(assistantMessage(first, text, second)))
        val conversation = Conversation(assistantId = assistant, messageNodes = listOf(node))
        val image = conversation.entries(node).first()

        assertNull(conversation.copy(assistantId = Uuid.random()).removeAlbumImage(image))
        val result = checkNotNull(conversation.removeAlbumImage(image))
        val updated = result.messageNodes.single().messages.single()
        assertEquals(node.messages.single().id, updated.id)
        assertEquals(listOf(UIMessagePart.Text("[图片已删除]"), text, second), updated.parts)
    }

    @Test
    fun removingCompressedImagePreservesSummaryAndCoverage() {
        val node = MessageNode(messages = listOf(assistantMessage(first)))
        val conversation = Conversation(
            assistantId = assistant,
            messageNodes = listOf(node, MessageNode.of(UIMessage.user("current"))),
            compressedMessageNodeIds = setOf(node.id),
            compressedSummary = "image summary",
            compressedSummaryStateJson = "state",
        )
        val updated = checkNotNull(conversation.removeAlbumImage(conversation.entries(node).single()))
        assertEquals(listOf(UIMessagePart.Text("[图片已删除]")), updated.messageNodes.first().messages.single().parts)
        assertEquals(conversation.compressedSummary, updated.compressedSummary)
        assertEquals(conversation.compressedSummaryStateJson, updated.compressedSummaryStateJson)
        assertEquals(conversation.compressedMessageNodeIds, updated.compressedMessageNodeIds)
    }

    @Test
    fun sortsNewestImagesFirstAcrossMonthsWithoutReorderingToolImages() {
        val older = MessageNode(messages = listOf(
            assistantMessage(other).copy(createdAt = LocalDateTime(2026, 11, 30, 23, 59)),
        ))
        val newer = MessageNode(messages = listOf(assistantMessage(imageTool(listOf(first, second)))))
        val conversation = Conversation(assistantId = assistant, messageNodes = listOf(older, newer))

        val entries = projectAssistantAlbum(listOf(conversation.row(older), conversation.row(newer)))

        assertEquals(listOf(first.url, second.url, other.url), entries.map { it.imageUrl })
        assertEquals(listOf(12, 12, 11), entries.map { it.createdAt.month.ordinal + 1 })
    }

    private fun Conversation.entries(node: MessageNode) = row(node).albumImages()

    private fun Conversation.row(node: MessageNode) = AssistantAlbumMessageRow(
        nodeId = node.id.toString(),
        conversationId = id.toString(),
        assistantId = assistantId.toString(),
        conversationTitle = title,
        messages = JsonInstant.encodeToString(node.messages),
    )

    private fun assistantMessage(vararg parts: UIMessagePart) = UIMessage(
        role = MessageRole.ASSISTANT,
        createdAt = LocalDateTime(2026, 12, 7, 9, 30),
        parts = parts.toList(),
    )

    private fun imageTool(output: List<UIMessagePart>) =
        UIMessagePart.Tool("generate-1", "generate_image", "{}", output)
}
