package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationHandler
import me.rerere.rikkahub.data.ai.transformers.OCR_FAILURE_MARKER
import me.rerere.rikkahub.data.ai.transformers.OcrFailureException
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.chatInputTransformers
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryScope
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.Moment
import me.rerere.rikkahub.data.repository.MomentComment
import me.rerere.rikkahub.data.repository.MomentRepository
import me.rerere.rikkahub.data.voice.supportsImageInput
import me.rerere.rikkahub.data.voice.voiceCallSummaryPrompt
import me.rerere.rikkahub.data.voice.withoutVoiceCallAudioTagsForNormalContext
import kotlin.uuid.Uuid

internal class MomentsReplyGenerator(
    private val settingsStore: SettingsStore,
    private val momentRepository: MomentRepository,
    private val memoryRepository: MemoryRepository,
    private val generationHandler: GenerationHandler,
    private val templateTransformer: TemplateTransformer,
) {
    suspend fun generateMomentReaction(
        moment: Moment,
        assistant: Assistant,
        conversation: Conversation,
        beforeRequest: suspend () -> Unit,
    ): MomentReactionGeneration {
        val settings = settingsStore.settingsFlow.value
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            ?: return MomentReactionGeneration.ModelUnavailable
        val needsImageDescription = moment.imageUris.isNotEmpty() && moment.imageDescription.isBlank()
        if (!needsImageDescription) {
            return generateReactionAttempt(
                settings = settings,
                assistant = assistant,
                model = model,
                conversation = conversation,
                beforeRequest = beforeRequest,
                moment = moment,
                imageDescription = moment.imageDescription.takeIf(String::isNotBlank),
                attachImages = false,
            ).toGenerationResult()
        }

        val resolved = resolveMomentsImageReaction(
            directVisionSupported = model.supportsImageInput(),
            ocrConfigured = settings.hasConfiguredVisionOcrModel(),
            directVisionAttempt = {
                generateReactionAttempt(
                    settings = settings,
                    assistant = assistant.copy(reasoningLevel = ReasoningLevel.OFF),
                    model = model,
                    conversation = conversation,
                    beforeRequest = beforeRequest,
                    moment = moment,
                    imageDescription = null,
                    attachImages = true,
                )
            },
            runOcr = { performMomentOcr(moment.imageUris.take(MomentRepository.MAX_IMAGES), beforeRequest) },
            textReaction = { description ->
                generateReactionAttempt(
                    settings = settings,
                    assistant = assistant.copy(reasoningLevel = ReasoningLevel.OFF),
                    model = model,
                    conversation = conversation,
                    beforeRequest = beforeRequest,
                    moment = moment,
                    imageDescription = description,
                    attachImages = false,
                )
            },
        )
        return when (resolved) {
            is MomentsImageReactionResolution.Ready -> MomentReactionGeneration.Ready(resolved.reaction)
            MomentsImageReactionResolution.OcrNotConfiguredAfterVisionFailure ->
                MomentReactionGeneration.OcrNotConfiguredAfterVisionFailure
            MomentsImageReactionResolution.OcrNotConfiguredWithoutVision ->
                MomentReactionGeneration.OcrNotConfiguredWithoutVision
            is MomentsImageReactionResolution.OcrFailed -> MomentReactionGeneration.OcrFailed(resolved.detail)
            MomentsImageReactionResolution.EmptyText -> MomentReactionGeneration.EmptyText
            MomentsImageReactionResolution.InvalidResponse -> MomentReactionGeneration.InvalidResponse
        }
    }

    private suspend fun generateReactionAttempt(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversation: Conversation,
        beforeRequest: suspend () -> Unit,
        moment: Moment,
        imageDescription: String?,
        attachImages: Boolean,
    ): MomentsReactionAttempt {
        val timelineContext = buildTimelineContext(moment.assistantId, excludeMomentId = moment.id)
        val imageInstruction = when {
            attachImages -> """
                This moment includes attached images. After the JSON response, include an [image_desc]...[/image_desc]
                block with a concise objective visual description. Do not put image description text inside JSON.comment.
            """.trimIndent()
            imageDescription != null -> """
                Use the standalone OCR description below as context. After the JSON response, include an optional
                [image_desc]...[/image_desc] block with a concise objective description. Do not put it in JSON.comment.
            """.trimIndent()
            else -> ""
        }
        val prompt = """
            Generate the assistant's private reaction to this user Moment.
            Output only JSON with optional fields: {"like": true|false, "comment": "short natural comment"}.
            The comment should be brief, intimate, and specific. It may be empty.

            Recent Moments context:
            $timelineContext

            Current Moment:
            ${moment.content}
            Images: ${moment.imageUris.size}
            Stored image description: ${imageDescription?.takeIf(String::isNotBlank) ?: "(none yet)"}

            $imageInstruction
        """.trimIndent()
        val parts = buildList {
            add(UIMessagePart.Text(prompt))
            if (attachImages) {
                moment.imageUris.take(MomentRepository.MAX_IMAGES).forEach { uri ->
                    add(UIMessagePart.Image(uri))
                }
            }
        }
        val text = generateText(
            settings = settings,
            assistant = assistant,
            model = model,
            conversation = conversation,
            beforeRequest = beforeRequest,
            messages = listOf(UIMessage(role = MessageRole.USER, parts = parts)),
        )
        if (text.isBlank()) return MomentsReactionAttempt.EmptyText
        val parsed = parseMomentReaction(text) ?: return MomentsReactionAttempt.InvalidResponse
        return MomentsReactionAttempt.Ready(parsed)
    }

    private suspend fun performMomentOcr(
        imageUris: List<String>,
        beforeRequest: suspend () -> Unit,
    ): MomentsOcrAttempt {
        val descriptions = mutableListOf<String>()
        imageUris.forEachIndexed { index, uri ->
            var failure: OcrFailureException? = null
            beforeRequest()
            val result = OcrTransformer.performOcr(
                part = UIMessagePart.Image(uri),
                onError = { failure = it },
            )
            if (result == OCR_FAILURE_MARKER) {
                val detail = failure?.let(::momentsOcrFailureDetail)
                    ?: "OCR returned a failure marker without a reported reason."
                return MomentsOcrAttempt.Failed(detail)
            }
            val label = if (imageUris.size > 1) "Image ${index + 1}: " else ""
            descriptions += label + result.trim()
        }
        val description = descriptions.joinToString("\n").trim()
        return if (description.isBlank()) {
            MomentsOcrAttempt.Failed("OCR returned no image description.")
        } else {
            MomentsOcrAttempt.Success(description)
        }
    }

    private fun momentsOcrFailureDetail(failure: OcrFailureException): String =
        failure.userMessage().substringBefore("；本轮")

    suspend fun generateCommentReply(
        moment: Moment,
        comments: List<MomentComment>,
        target: MomentComment,
        assistant: Assistant,
        conversation: Conversation,
        beforeRequest: suspend () -> Unit,
    ): CommentGenerationResult {
        val settings = settingsStore.settingsFlow.value
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            ?: return CommentGenerationResult.ModelUnavailable
        val prompt = """
            Reply as the assistant in a Moments comment thread.
            Keep it natural and short. Return only the reply text, no JSON and no markdown.

            Original Moment:
            ${moment.content}
            Hidden context note:
            ${moment.contextNote.ifBlank { "(none)" }}
            Image description:
            ${moment.imageDescription.ifBlank { "(none)" }}

            Recent comments:
            ${comments.takeLast(10).joinToString("\n") { "${it.author.value}: ${it.content}" }}

            Reply to this user comment:
            ${target.content}
        """.trimIndent()
        val text = generateText(
            settings = settings,
            assistant = assistant,
            model = model,
            conversation = conversation,
            beforeRequest = beforeRequest,
            messages = listOf(UIMessage.user(prompt)),
        ).trim()
        return text.takeIf { it.isNotBlank() }
            ?.let(CommentGenerationResult::Ready)
            ?: CommentGenerationResult.EmptyText
    }

    private suspend fun buildTimelineContext(assistantId: Uuid, excludeMomentId: Uuid): String {
        return momentRepository.getTimeline(assistantId)
            .map { it.moment }
            .filterNot { it.id == excludeMomentId }
            .take(3)
            .joinToString("\n") { moment ->
                "${moment.author.value}: ${moment.content.take(160)}"
            }
            .ifBlank { "(none)" }
    }

    private suspend fun generateText(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversation: Conversation,
        beforeRequest: suspend () -> Unit,
        messages: List<UIMessage>,
    ): String {
        var output = ""
        val chatHistory = trimMomentsChatHistory(
            conversation.messagesForGeneration()
                .map(UIMessage::withoutVoiceCallAudioTagsForNormalContext)
        )
        val memories = memoryRepository.getMemories(MemoryScope.assistant(assistant.id))
        beforeRequest()
        generationHandler.generateText(
            settings = settings,
            model = model,
            conversationId = conversation.id,
            sessionIdOverride = "moments-${conversation.id}",
            requestSource = "Moments",
            diagnosticTurn = conversation.currentMessages.count { it.role == MessageRole.USER },
            messages = chatHistory + messages,
            inputTransformers = chatInputTransformers + templateTransformer,
            assistant = assistant.copy(streamOutput = false),
            conversationSystemPrompt = conversation.customSystemPrompt,
            conversationContextSummary = conversation.compressedSummary,
            conversationModeInjectionIds = conversation.modeInjectionIds,
            conversationLorebookIds = conversation.lorebookIds,
            runtimeStateSystemPrompt = conversation.voiceCallSummaryPrompt(),
            memories = memories,
            includeMemoriesInPrompt = assistant.enableMemory,
            tools = emptyList(),
            maxSteps = 1,
        ).collect { chunk ->
            if (chunk is GenerationChunk.Messages) {
                output = chunk.messages.lastOrNull()?.parts?.asPlainText().orEmpty()
            }
        }
        return output
    }

    private fun MomentsReactionAttempt.toGenerationResult(): MomentReactionGeneration = when (this) {
        is MomentsReactionAttempt.Ready -> MomentReactionGeneration.Ready(reaction)
        MomentsReactionAttempt.EmptyText -> MomentReactionGeneration.EmptyText
        MomentsReactionAttempt.InvalidResponse -> MomentReactionGeneration.InvalidResponse
    }

    private fun List<UIMessagePart>.asPlainText(): String {
        return joinToString("\n") { part ->
            when (part) {
                is UIMessagePart.Text -> part.text
                is UIMessagePart.Image -> "[image: ${part.url}]"
                is UIMessagePart.Video -> "[video: ${part.url}]"
                is UIMessagePart.Audio -> "[audio]"
                is UIMessagePart.Document -> "[document: ${part.fileName}]"
                else -> ""
            }
        }.trim()
    }
}

internal sealed interface MomentReactionGeneration {
    data class Ready(val reaction: MomentsImageReaction) : MomentReactionGeneration
    data object EmptyText : MomentReactionGeneration
    data object InvalidResponse : MomentReactionGeneration
    data object ModelUnavailable : MomentReactionGeneration
    data object OcrNotConfiguredAfterVisionFailure : MomentReactionGeneration
    data object OcrNotConfiguredWithoutVision : MomentReactionGeneration
    data class OcrFailed(val detail: String) : MomentReactionGeneration
}

internal sealed interface CommentGenerationResult {
    data class Ready(val text: String) : CommentGenerationResult
    data object EmptyText : CommentGenerationResult
    data object ModelUnavailable : CommentGenerationResult
}
