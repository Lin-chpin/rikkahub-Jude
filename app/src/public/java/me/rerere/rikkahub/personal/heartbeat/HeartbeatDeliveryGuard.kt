package me.rerere.rikkahub.personal.heartbeat

import android.content.Context
import kotlinx.coroutines.flow.first
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.VoiceCallSessionRegistry
import kotlin.uuid.Uuid

enum class HeartbeatDeliveryBlock {
    VOICE_CALL_ACTIVE,
    CONVERSATION_BUSY,
    USER_REPLY_PENDING,
    USER_RETURNED,
    HEARTBEAT_DISABLED,
    TARGET_CHANGED,
}

// Preference activity is assistant-wide. Only an advance during this run can invalidate delivery.
internal data class HeartbeatRunActivity(val startedAtMillis: Long, val initialLastUserMessageAt: Long) {
    fun hasNewUserMessage(lastUserMessageAt: Long): Boolean =
        lastUserMessageAt > maxOf(initialLastUserMessageAt, startedAtMillis)
}

/** Rechecks all user-facing delivery hazards immediately before a heartbeat is written. */
class HeartbeatDeliveryGuard(
    private val context: Context,
    private val chatService: ChatService,
    private val conversationRepository: ConversationRepository,
) {
    internal suspend fun beforeGeneration(
        conversationId: Uuid,
        expectedAssistantId: String,
        lastMessage: UIMessage?,
        repairAssistantActivity: Boolean,
    ): HeartbeatDeliveryBlock? {
        if (VoiceCallSessionRegistry.isActive()) return HeartbeatDeliveryBlock.VOICE_CALL_ACTIVE
        heartbeatConversationBlock(lastMessage?.role, isConversationGenerating(conversationId))?.let { return it }
        currentConfigurationBlock(expectedAssistantId)?.let { return it }
        if (repairAssistantActivity && lastMessage != null) {
            HeartbeatUserActivity.repairAssistantTimestamp(context, lastMessage, expectedAssistantId)
        }
        return null
    }

    internal suspend fun beforeDelivery(
        conversationId: Uuid,
        activityAtStart: HeartbeatRunActivity,
        expectedAssistantId: String,
        lastMessage: suspend () -> UIMessage? = {
            conversationRepository.getConversationById(conversationId)?.currentMessages?.lastOrNull()
        },
    ): HeartbeatDeliveryBlock? {
        if (VoiceCallSessionRegistry.isActive()) return HeartbeatDeliveryBlock.VOICE_CALL_ACTIVE
        val last = lastMessage()
        heartbeatConversationBlock(last?.role, isConversationGenerating(conversationId))?.let { return it }
        currentConfigurationBlock(expectedAssistantId)?.let { return it }
        val store = HeartbeatConfigStore(context, expectedAssistantId)
        val lastUserMessageAt = try { store.lastUserMessageAt() } finally { store.close() }
        return HeartbeatDeliveryBlock.USER_RETURNED
            .takeIf { activityAtStart.hasNewUserMessage(lastUserMessageAt) }
    }

    internal fun userActivityWatermark(expectedAssistantId: String): Long {
        val store = HeartbeatConfigStore(context, expectedAssistantId)
        return try { store.lastUserMessageAt() } finally { store.close() }
    }

    private fun currentConfigurationBlock(expectedAssistantId: String): HeartbeatDeliveryBlock? {
        val store = HeartbeatConfigStore(context, expectedAssistantId)
        val config = store.read()
        store.close()
        if (!config.enabled) return HeartbeatDeliveryBlock.HEARTBEAT_DISABLED
        if (config.assistantId != null && config.assistantId != expectedAssistantId) {
            return HeartbeatDeliveryBlock.TARGET_CHANGED
        }
        return null
    }

    private suspend fun isConversationGenerating(conversationId: Uuid): Boolean =
        chatService.getConversationJobs().first()[conversationId]?.isActive == true
}

internal fun heartbeatConversationBlock(
    lastMessageRole: MessageRole?,
    conversationBusy: Boolean,
): HeartbeatDeliveryBlock? = when {
    lastMessageRole == MessageRole.USER -> HeartbeatDeliveryBlock.USER_REPLY_PENDING
    conversationBusy -> HeartbeatDeliveryBlock.CONVERSATION_BUSY
    else -> null
}
