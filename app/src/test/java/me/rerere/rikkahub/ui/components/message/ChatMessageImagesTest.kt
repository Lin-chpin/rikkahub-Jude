package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun changesStacksAtAQuarterWidthOrOnAFlick() {
        assertEquals(0, chatPhotoSwipeStep(24f, 100f, 799f, 800f))
        assertEquals(1, chatPhotoSwipeStep(-25f, 100f, 0f, 800f))
        assertEquals(-1, chatPhotoSwipeStep(25f, 100f, 0f, 800f))
        assertEquals(1, chatPhotoSwipeStep(-8f, 100f, -800f, 800f))
        assertEquals(-1, chatPhotoSwipeStep(8f, 100f, 800f, 800f))
    }
}
