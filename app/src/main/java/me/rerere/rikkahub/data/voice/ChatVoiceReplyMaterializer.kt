package me.rerere.rikkahub.data.voice

import android.util.Log
import me.rerere.ai.core.MessageRole
import me.rerere.ai.util.GenerationResponseDiagnostics
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlin.uuid.Uuid

private const val TAG = "ChatVoiceReply"

class ChatVoiceReplyMaterializer(
    private val audioGenerator: ChatVoiceReplyAudioGenerator,
) {
    suspend fun materialize(
        conversation: Conversation,
        generationBaseMessageIds: Set<Uuid>,
        onUpdate: (Conversation) -> Unit,
        settings: Settings,
        diagnostics: GenerationResponseDiagnostics? = null,
        onTranscript: ((String) -> Unit)? = null,
    ) {
        val currentMessages = conversation.currentMessages
        val target = findChatVoiceReplyMaterializationTarget(
            messages = currentMessages,
            generationBaseMessageIds = generationBaseMessageIds,
            onTranscript = onTranscript,
        ) ?: run {
            val inspection = inspectChatVoiceReplyMaterialization(
                conversation = conversation,
                generationBaseMessageIds = generationBaseMessageIds,
            )
            diagnostics?.tool(
                CHAT_VOICE_REPLY_TOOL_NAME,
                if (inspection.latestNewToolMessageId == null) "skipped" else "failure",
                voiceError = inspection.latestNewToolMessageId?.let { ChatVoiceReplyErrorCode.TOOL_FAILURE.name },
                materialization = true,
            )
            inspection.latestNewToolMessageId?.let { toolMessageId ->
                onUpdate(
                    conversation.updateReplyMessage(toolMessageId) { message ->
                        message.withChatVoiceReplyToolError(
                            ChatVoiceReplyError(ChatVoiceReplyErrorCode.TOOL_FAILURE)
                        )
                    }
                )
            }
            return
        }
        val result = try {
            materializeReply(conversation.id, target, settings)
        } catch (failure: Throwable) {
            diagnostics?.tool(
                CHAT_VOICE_REPLY_TOOL_NAME,
                if (failure is CancellationException) "cancelled" else "failure",
                error = failure,
                materialization = true,
                transcriptStripped = target.parsedReply.transcriptStripped,
                translatedSegment = target.parsedReply.segments.any { it.hasInlineTranslation },
            )
            throw failure
        }
        val voiceError = result.newError ?: target.toolError
        diagnostics?.tool(
            CHAT_VOICE_REPLY_TOOL_NAME,
            if (voiceError == null) "success" else "failure",
            voiceError = voiceError?.code?.name,
            error = result.failure,
            materialization = true,
            transcriptStripped = target.parsedReply.transcriptStripped,
            translatedSegment = target.parsedReply.segments.any { it.hasInlineTranslation },
        )
        val updated = conversation.updateReplyMessage(target.replyMessage.id) { result.message }
        onUpdate(result.newError?.let { updated.updateChatVoiceReplyToolError(target.toolMessageId, it) } ?: updated)
    }

    internal suspend fun materializeReply(
        conversationId: Uuid,
        target: ChatVoiceReplyMaterializationTarget,
        settings: Settings,
    ): ChatVoiceReplyMaterializationResult {
        val replyMessage = target.replyMessage
        val parsedReply = target.parsedReply
        if (target.toolError != null) {
            return ChatVoiceReplyMaterializationResult(replyMessage.withChatVoiceReplyPlainText(parsedReply))
        }

        val provider = settings.getSelectedTTSProvider()
        val configurationError = provider?.configurationError()
        if (provider == null || configurationError != null) {
            return ChatVoiceReplyMaterializationResult(
                message = replyMessage.withChatVoiceReplyPlainText(parsedReply),
                newError = configurationError ?: ChatVoiceReplyError(ChatVoiceReplyErrorCode.NO_MODEL),
            )
        }

        var materialized = replyMessage.withChatVoiceReply(parsedReply)

        try {
            materialized.chatVoiceReplyVoiceSegments().forEach { (segmentIndex, segment) ->
                val audioGroups = audioGenerator.generate(
                    text = segment.text,
                    provider = provider,
                    englishOnly = settings.displaySetting.ttsEnglishOnly,
                    onlyReadQuoted = settings.displaySetting.ttsOnlyReadQuoted,
                )
                if (audioGroups.isEmpty()) {
                    throw ChatVoiceReplyGenerationException(ChatVoiceReplyErrorCode.EMPTY_AUDIO)
                }
                materialized = materialized.expandChatVoiceReplySegment(
                    segmentIndex = segmentIndex,
                    replacements = audioGroups.map { group ->
                        segment.copy(
                            text = group.text,
                            audioSegments = group.audioSegments,
                        )
                    },
                )
            }
        } catch (error: Throwable) {
            discardAudio(materialized)
            if (error is CancellationException) throw error
            val voiceError = classifyChatVoiceReplyError(error)
            val causeTypes = generateSequence(error as Throwable?) { it.cause }
                .take(8)
                .joinToString(">") { it::class.simpleName ?: "Throwable" }
            Log.w(TAG, "Audio materialization failed conversation=$conversationId code=${voiceError.code} causes=$causeTypes")
            return ChatVoiceReplyMaterializationResult(
                message = replyMessage.withChatVoiceReplyPlainText(parsedReply),
                newError = voiceError,
                failure = error,
            )
        }
        return ChatVoiceReplyMaterializationResult(materialized)
    }

    internal suspend fun discardAudio(message: UIMessage) {
        audioGenerator.discard(message.chatVoiceReply()?.segments.orEmpty().flatMap { it.audioSegments })
    }
}

internal data class ChatVoiceReplyMaterializationResult(
    val message: UIMessage,
    val newError: ChatVoiceReplyError? = null,
    val failure: Throwable? = null,
)

internal data class ChatVoiceReplyMaterializationTarget(
    val replyMessage: UIMessage,
    val toolMessageId: Uuid,
    val parsedReply: ParsedChatVoiceReply,
    val toolError: ChatVoiceReplyError?,
)

internal data class ChatVoiceReplyMaterializationInspection(
    val voiceToolMessages: Int,
    val executedVoiceToolMessages: Int,
    val newExecutedVoiceToolMessages: Int,
    val latestExecutedToolIndex: Int?,
    val latestNewExecutedToolIndex: Int?,
    val latestNewToolMessageId: Uuid?,
    val assistantCandidatesAfterTool: Int,
    val argumentCandidatesAfterTool: Int,
    val parseableCandidatesAfterTool: Int,
    val matchedReplyMessageId: Uuid?,
)

internal fun ChatVoiceReplyMaterializationInspection.toDiagnosticDetails(): String = buildString {
    append("voiceToolMessages=")
    append(voiceToolMessages)
    append(" executedVoiceToolMessages=")
    append(executedVoiceToolMessages)
    append(" newExecutedVoiceToolMessages=")
    append(newExecutedVoiceToolMessages)
    append(" latestExecutedToolIndex=")
    append(latestExecutedToolIndex ?: "none")
    append(" latestNewExecutedToolIndex=")
    append(latestNewExecutedToolIndex ?: "none")
    append(" latestNewToolMessageId=")
    append(latestNewToolMessageId ?: "none")
    append(" assistantCandidatesAfterTool=")
    append(assistantCandidatesAfterTool)
    append(" argumentCandidatesAfterTool=")
    append(argumentCandidatesAfterTool)
    append(" parseableCandidatesAfterTool=")
    append(parseableCandidatesAfterTool)
    append(" matchedReplyMessageId=")
    append(matchedReplyMessageId ?: "none")
}

internal fun inspectChatVoiceReplyMaterialization(
    conversation: Conversation,
    generationBaseMessageIds: Set<Uuid>,
): ChatVoiceReplyMaterializationInspection {
    val messages = conversation.currentMessages
    val voiceToolEntries = messages.withIndex().filter { (_, message) ->
        message.parts.any { part ->
            part is UIMessagePart.Tool && part.toolName == CHAT_VOICE_REPLY_TOOL_NAME
        }
    }
    val executedVoiceToolEntries = voiceToolEntries.filter { (_, message) ->
        message.parts.any { part ->
            part is UIMessagePart.Tool &&
                part.toolName == CHAT_VOICE_REPLY_TOOL_NAME &&
                part.isExecuted
        }
    }
    val newExecutedVoiceToolEntries = executedVoiceToolEntries.filter { (_, message) ->
        message.id !in generationBaseMessageIds
    }
    val latestExecutedToolIndex = executedVoiceToolEntries.lastOrNull()?.index
    val latestNewExecutedToolEntry = newExecutedVoiceToolEntries.lastOrNull()
    val latestNewExecutedToolIndex = latestNewExecutedToolEntry?.index
    val candidates = latestNewExecutedToolIndex
        ?.let { messages.drop(it).asReversed() }
        .orEmpty()
    val assistantCandidates = candidates.filter { it.role == MessageRole.ASSISTANT }
    val argumentCandidates = assistantCandidates.filter { it.chatVoiceReplyDraft() != null }
    val target = findChatVoiceReplyMaterializationTarget(messages, generationBaseMessageIds)

    return ChatVoiceReplyMaterializationInspection(
        voiceToolMessages = voiceToolEntries.size,
        executedVoiceToolMessages = executedVoiceToolEntries.size,
        newExecutedVoiceToolMessages = newExecutedVoiceToolEntries.size,
        latestExecutedToolIndex = latestExecutedToolIndex,
        latestNewExecutedToolIndex = latestNewExecutedToolIndex,
        latestNewToolMessageId = latestNewExecutedToolEntry?.value?.id,
        assistantCandidatesAfterTool = assistantCandidates.size,
        argumentCandidatesAfterTool = argumentCandidates.size,
        parseableCandidatesAfterTool = argumentCandidates.size,
        matchedReplyMessageId = target?.replyMessage?.id,
    )
}

internal fun findChatVoiceReplyMaterializationTarget(
    messages: List<UIMessage>,
    generationBaseMessageIds: Set<Uuid>,
    onTranscript: ((String) -> Unit)? = null,
): ChatVoiceReplyMaterializationTarget? {
    val toolMessageIndex = messages.indexOfLast { message ->
        message.id !in generationBaseMessageIds && message.parts.any { part ->
            part is UIMessagePart.Tool &&
                part.toolName == CHAT_VOICE_REPLY_TOOL_NAME &&
                part.isExecuted
        }
    }
    if (toolMessageIndex < 0) return null

    val toolMessage = messages[toolMessageIndex]
    if (toolMessage.role != MessageRole.ASSISTANT) return null
    val reply = toolMessage.chatVoiceReplyDraft(onTranscript) ?: return null
    val replyMessage = messages
        .drop(toolMessageIndex + 1)
        .asReversed()
        .firstOrNull { message ->
            message.role == MessageRole.ASSISTANT && message.parts.any { part ->
                part is UIMessagePart.Text && part.text.isNotBlank()
            }
        } ?: toolMessage
    return ChatVoiceReplyMaterializationTarget(
        replyMessage = replyMessage,
        toolMessageId = toolMessage.id,
        parsedReply = reply,
        toolError = toolMessage.parts.filterIsInstance<UIMessagePart.Tool>()
            .firstNotNullOfOrNull { it.chatVoiceReplyError() },
    )
}

private fun Conversation.updateReplyMessage(
    messageId: Uuid,
    transform: (UIMessage) -> UIMessage,
): Conversation = copy(
    messageNodes = messageNodes.map { node ->
        if (node.messages.none { it.id == messageId }) {
            node
        } else {
            node.copy(
                messages = node.messages.map { message ->
                    if (message.id == messageId) transform(message) else message
                }
            )
        }
    }
)

private fun Conversation.updateChatVoiceReplyToolError(
    toolMessageId: Uuid,
    error: ChatVoiceReplyError,
): Conversation = updateReplyMessage(toolMessageId) { message ->
    message.withChatVoiceReplyToolError(error)
}
