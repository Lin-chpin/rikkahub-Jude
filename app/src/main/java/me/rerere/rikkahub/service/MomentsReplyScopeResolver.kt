package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.momentScopeId
import kotlin.uuid.Uuid

internal data class MomentsReplyScope(
    val assistant: Assistant,
    val conversation: Conversation,
    val notificationConversationId: Uuid?,
)

internal class MomentsReplyScopeResolver(
    private val getConversation: suspend (Uuid) -> Conversation?,
    private val getRecentConversation: suspend (Uuid) -> Conversation?,
    private val getCompatibleConversation: suspend (Assistant) -> Conversation?,
) {
    suspend fun resolve(scopeId: Uuid, assistants: List<Assistant>): MomentsReplyScope? {
        val scopedConversation = getConversation(scopeId)
        if (scopedConversation != null) {
            val assistant = assistants.firstOrNull { it.id == scopedConversation.assistantId }
            if (assistant != null && scopedConversation.momentScopeId(assistant) == scopeId) {
                return if (assistant.momentsEnabled) {
                    MomentsReplyScope(assistant, scopedConversation, scopedConversation.id)
                } else {
                    null
                }
            }
        }

        val assistant = assistants.firstOrNull { it.id == scopeId && it.momentsEnabled } ?: return null
        val recent = getRecentConversation(assistant.id)
        val conversation = if (recent == null || recent.momentScopeId(assistant) == scopeId) {
            recent
        } else {
            getCompatibleConversation(assistant)?.takeIf { it.momentScopeId(assistant) == scopeId }
        }
        return MomentsReplyScope(
            assistant = assistant,
            conversation = conversation ?: Conversation(id = scopeId, assistantId = assistant.id, messageNodes = emptyList()),
            notificationConversationId = conversation?.id,
        )
    }
}
