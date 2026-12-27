package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class HistoricalVideoContextTest {
    @Test
    fun `keeps video in latest user message and collapses earlier videos`() {
        val latestVideo = UIMessagePart.Video("file:///tmp/latest.mp4")
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("First clip"),
                    UIMessagePart.Video("file:///tmp/first.mp4"),
                ),
            ),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("Got it"),
                    UIMessagePart.Video("file:///tmp/reply.mp4"),
                ),
            ),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("Latest clip"),
                    latestVideo,
                ),
            ),
        )

        val projected = messages.withHistoricalVideosAsText()

        assertEquals(
            listOf(
                UIMessagePart.Text("First clip"),
                UIMessagePart.Text("[历史视频片段，已省略原文件]"),
            ),
            projected[0].parts,
        )
        assertEquals(
            listOf(
                UIMessagePart.Text("Got it"),
                UIMessagePart.Text("[历史视频片段，已省略原文件]"),
            ),
            projected[1].parts,
        )
        assertSame(messages[2], projected[2])
        assertEquals(listOf(UIMessagePart.Text("Latest clip"), latestVideo), projected[2].parts)
    }

    @Test
    fun `does not mutate messages when there are no videos or only a single user message`() {
        val noVideos = listOf(
            UIMessage.user("hello"),
            UIMessage.assistant("hi"),
            UIMessage.user("how are you"),
        )
        val projectedNoVideos = noVideos.withHistoricalVideosAsText()
        assertSame(noVideos[0], projectedNoVideos[0])
        assertSame(noVideos[1], projectedNoVideos[1])
        assertSame(noVideos[2], projectedNoVideos[2])

        val singleUserWithVideo = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Video("file:///tmp/only.mp4")),
            ),
        )
        val projectedSingle = singleUserWithVideo.withHistoricalVideosAsText()
        assertSame(singleUserWithVideo[0], projectedSingle[0])
    }
}
