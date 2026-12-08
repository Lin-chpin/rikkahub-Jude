package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageImagesTest {
    @Test
    fun projectsToolAndTopLevelImagesInOrderWithoutChangingToolOutput() {
        val generated = UIMessagePart.Image("file:///generated.png")
        val other = UIMessagePart.Image("file:///other.png")
        val direct = UIMessagePart.Image("file:///direct.png")
        val status = UIMessagePart.Text("Done")
        val imageTool = UIMessagePart.Tool("first", "generate_image", "{}", listOf(status, generated))
        val otherTool = UIMessagePart.Tool("second", "search_web", "{}", listOf(other))
        val parts = listOf(imageTool, otherTool, generated, status, direct)

        val stack = projectMessageImageStack(parts.groupMessageParts())

        assertEquals(MessageImageStack(0, listOf(generated, other, direct)), stack)
        assertEquals(listOf(status, generated), imageTool.output)
        assertEquals(listOf(other), otherTool.output)
    }

    @Test
    fun groupsMultipleDirectPhotoPartsIntoOneStack() {
        val first = UIMessagePart.Image("file:///user-first.png")
        val second = UIMessagePart.Image("file:///user-second.png")

        assertEquals(
            MessageImageStack(0, listOf(first, second)),
            projectMessageImageStack(listOf(first, second).groupMessageParts()),
        )
    }

    @Test
    fun anchorsTheWholeStackToTheFirstImageAfterEarlierText() {
        val caption = UIMessagePart.Text("Caption")
        val first = UIMessagePart.Image("file:///first.jpg")
        val second = UIMessagePart.Image("file:///second.jpg")
        val tool = UIMessagePart.Tool("tool", "generate_image", "{}", listOf(first, second))

        assertEquals(
            MessageImageStack(1, listOf(first, second)),
            projectMessageImageStack(listOf(caption, first, tool).groupMessageParts()),
        )
        assertNull(projectMessageImageStack(listOf(caption).groupMessageParts()))
    }

    @Test
    fun hidingThinkingAndToolCardsChangesOnlyChatProjectionAndKeepsToolImages() {
        val before = UIMessagePart.Text("Before")
        val generated = UIMessagePart.Image("file:///generated.png")
        val tool = UIMessagePart.Tool("tool", "generate_image", "{}", listOf(generated))
        val after = UIMessagePart.Text("After")
        val parts = listOf(before, tool, after)
        val grouped = parts.groupMessageParts()

        val displayed = grouped.forChatDisplay(hideThinkingAndToolCards = true)

        assertEquals(listOf(before, after), displayed.filterIsInstance<MessagePartBlock.ContentBlock>().map { it.part })
        assertTrue(grouped.any { it is MessagePartBlock.ThinkingBlock })
        assertEquals(MessageImageStack(1, listOf(generated)), projectMessageImageStack(grouped))
        assertEquals(listOf(before, tool, after), parts)
        assertEquals(
            1,
            projectMessageImageStackInsertionIndex(grouped, projectMessageImageStack(grouped), true),
        )
    }

    @Test
    fun hiddenEarlierToolCardRemapsLaterDirectImageStackAnchor() {
        val intro = UIMessagePart.Text("Intro")
        val tool = UIMessagePart.Tool("tool", "search_web", "{}")
        val image = UIMessagePart.Image("file:///direct.png")
        val grouped = listOf(intro, tool, image).groupMessageParts()
        val stack = projectMessageImageStack(grouped)

        assertEquals(2, projectMessageImageStackInsertionIndex(grouped, stack, hideThinkingAndToolCards = true))
    }

    @Test
    fun hiddenGeneratedImageStackStaysBeforeFollowingAssistantText() {
        val warning = "当前助手未配置生图参考图，本次未启用锁脸。"
        val image = UIMessagePart.Image("file:///generated.png")
        val tool = UIMessagePart.Tool(
            "tool",
            "generate_image",
            "{}",
            listOf(UIMessagePart.Text("""{"warning":"$warning"}"""), image),
        )
        val followingText = UIMessagePart.Text("The image is ready.")
        val grouped = listOf(tool, followingText).groupMessageParts()
        val stack = projectMessageImageStack(grouped)
        val displayed = grouped.forChatDisplay(hideThinkingAndToolCards = true)

        assertEquals(listOf(MessagePartBlock.NoticeBlock(warning)), displayed.take(1))
        assertEquals(1, projectMessageImageStackInsertionIndex(grouped, stack, true))
        assertEquals(followingText, (displayed[1] as MessagePartBlock.ContentBlock).part)
    }

    @Test
    fun changesStacksAtAQuarterWidthOrOnAFlick() {
        assertEquals(0, chatPhotoSwipeStep(24f, 100f, 799f, 800f))
        assertEquals(1, chatPhotoSwipeStep(-25f, 100f, 0f, 800f))
        assertEquals(-1, chatPhotoSwipeStep(25f, 100f, 0f, 800f))
        assertEquals(1, chatPhotoSwipeStep(-8f, 100f, -800f, 800f))
        assertEquals(-1, chatPhotoSwipeStep(8f, 100f, 800f, 800f))
    }
}
