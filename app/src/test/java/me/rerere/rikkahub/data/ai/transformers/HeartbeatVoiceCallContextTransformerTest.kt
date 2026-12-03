package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.REQUEST_VOICE_CALL_TOOL_NAME
import me.rerere.rikkahub.service.HEARTBEAT_VOICE_CALL_METADATA
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatVoiceCallContextTransformerTest {
    private val invitation = UIMessagePart.Tool(
        toolCallId = "call",
        toolName = REQUEST_VOICE_CALL_TOOL_NAME,
        input = """{"reason":"Hello"}""",
        output = listOf(UIMessagePart.Text("""{"status":"connected"}""")),
    )

    @Test
    fun heartbeatToolInNewConversationGetsNativeUserPredecessor() {
        val toolMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(invitation.copy(metadata = buildJsonObject {
                put(HEARTBEAT_VOICE_CALL_METADATA, true)
            })),
        )
        val savedHistory = listOf(toolMessage)

        val requestHistory = withHeartbeatVoiceCallContext(savedHistory)

        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), requestHistory.map { it.role })
        assertTrue(requestHistory.first().toText().contains("Scheduled heartbeat"))
        assertEquals(toolMessage, requestHistory.last())
        assertEquals(listOf(toolMessage), savedHistory)
    }

    @Test
    fun regularToolLeavesUserAndAssistantTurnsUntouched() {
        val user = UIMessage.user("Can we talk?")
        val call = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(invitation))
        val history = listOf(user, call)

        assertEquals(history, withHeartbeatVoiceCallContext(history))
    }

    @Test
    fun invitationKeepsSentinelEvidenceInTheConversationAndSendsOneNativeCall() {
        val heartbeatCall = invitation.copy(metadata = buildJsonObject {
            put(HEARTBEAT_VOICE_CALL_METADATA, true)
        })
        val screenshot = UIMessagePart.Image("file:///sentinel.jpg")
        val observation = UIMessagePart.Tool(
            toolCallId = "observation",
            toolName = "sentinel_observe",
            input = "{}",
            output = listOf(UIMessagePart.Text("""{"status":"observed"}""")),
        )
        val savedParts = listOf(heartbeatCall, observation, screenshot)
        val saved = UIMessage(role = MessageRole.ASSISTANT, parts = savedParts)

        val projected = withHeartbeatVoiceCallContext(listOf(saved))

        assertEquals(listOf(heartbeatCall), projected.last().parts)
        assertEquals(savedParts, saved.parts)
    }
}
