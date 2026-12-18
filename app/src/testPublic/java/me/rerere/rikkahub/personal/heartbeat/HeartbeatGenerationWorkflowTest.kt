package me.rerere.rikkahub.personal.heartbeat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Test

class HeartbeatGenerationWorkflowTest {
    private val prompt = UIMessage.user("heartbeat")
    private val tool = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool("id", "generate_image", "{}", listOf(UIMessagePart.Text("ok")))),
    )

    @Test
    fun preservesUserBoundariesWhenTheWindowWouldStartOnAnAssistantOrTool() {
        val assistant = Assistant(contextMessageLimitEnabled = true, contextMessageSize = 2)
        for (reply in listOf(UIMessage.assistant("answer"), tool)) {
            val messages = listOf(UIMessage.user("question"), reply, UIMessage.assistant("follow-up"))
            val request = heartbeatRequestMessages(messages, assistant, prompt)
            assertEquals(messages + prompt, request)
            assertEquals(MessageRole.USER, request.first().role)
        }
        val orphan = listOf(tool, UIMessage.assistant("follow-up"))
        assertEquals(listOf(prompt), heartbeatRequestMessages(orphan, assistant, prompt))
    }

    @Test
    fun respectsDisabledLimitAndSkipsOnlyTheOrphanPrefix() {
        val history = listOf(UIMessage.user("a"), tool, UIMessage.user("b"), UIMessage.assistant("c"))
        val assistant = Assistant(contextMessageLimitEnabled = false, contextMessageSize = 1)
        assertEquals(history + prompt, heartbeatRequestMessages(listOf(tool) + history, assistant, prompt))
        val limited = assistant.copy(contextMessageLimitEnabled = true, contextMessageSize = 2)
        assertEquals(history.takeLast(2) + prompt, heartbeatRequestMessages(history, limited, prompt))
    }

    @Test
    fun dropsTrailingUserMessagesBeforeAppendingHeartbeatPrompt() {
        val history = listOf(UIMessage.user("a"), UIMessage.assistant("b"), UIMessage.user("pending"))
        val assistant = Assistant(contextMessageLimitEnabled = false, contextMessageSize = 0)
        assertEquals(
            history.take(2) + prompt,
            heartbeatRequestMessages(history, assistant, prompt),
        )
    }
}
