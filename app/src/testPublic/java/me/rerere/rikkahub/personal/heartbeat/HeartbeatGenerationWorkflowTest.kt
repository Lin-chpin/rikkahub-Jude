package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

class HeartbeatGenerationWorkflowTest {
    private val prompt = UIMessage.user("heartbeat")
    private val tool = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool("id", "generate_image", "{}", listOf(UIMessagePart.Text("ok")))),
    )

    @Test
    fun skipsLeadingOrphanAssistantAndToolPrefix() {
        val history = listOf(UIMessage.user("a"), tool, UIMessage.user("b"), UIMessage.assistant("c"))
        assertEquals(history + prompt, heartbeatRequestMessages(listOf(tool) + history, prompt))
        val orphan = listOf(tool, UIMessage.assistant("follow-up"))
        assertEquals(listOf(prompt), heartbeatRequestMessages(orphan, prompt))
    }

    @Test
    fun dropsTrailingUserMessagesBeforeAppendingHeartbeatPrompt() {
        val history = listOf(UIMessage.user("a"), UIMessage.assistant("b"), UIMessage.user("pending"))
        assertEquals(
            history.take(2) + prompt,
            heartbeatRequestMessages(history, prompt),
        )
    }
}
