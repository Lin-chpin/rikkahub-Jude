package me.rerere.rikkahub.ui.pages.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.MessageRole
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
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryScope
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.rikkahub.data.voice.supportsImageInput
import me.rerere.rikkahub.data.voice.hasConfiguredVoiceCallOcr
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.voice.voiceCallSummaryPrompt
import me.rerere.rikkahub.data.voice.withoutVoiceCallAudioTagsForNormalContext
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.Moment
import me.rerere.rikkahub.data.repository.MomentAuthor
import me.rerere.rikkahub.data.repository.MomentComment
import me.rerere.rikkahub.data.repository.MomentEntry
import me.rerere.rikkahub.data.repository.MomentProfile
import me.rerere.rikkahub.data.repository.MomentRepository
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

class MomentsVM(
    private val settingsStore: SettingsStore,
    private val momentRepository: MomentRepository,
    private val conversationRepository: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val generationHandler: GenerationHandler,
    private val templateTransformer: TemplateTransformer,
    val filesManager: FilesManager,
) : ViewModel() {
    private val _processing = MutableStateFlow(false)
    val processing: StateFlow<Boolean> = _processing.asStateFlow()
    private val _refreshReports = MutableSharedFlow<MomentsRefreshReport>(extraBufferCapacity = 1)
    val refreshReports: SharedFlow<MomentsRefreshReport> = _refreshReports.asSharedFlow()
    private val processingIds = mutableSetOf<String>()

    fun observeTimeline(assistantId: Uuid): Flow<List<MomentEntry>> = momentRepository.observeTimeline(assistantId)

    fun observeProfile(assistantId: Uuid): Flow<MomentProfile> = momentRepository.observeProfile(assistantId)

    fun observeHasUnread(assistantId: Uuid): Flow<Boolean> = momentRepository.observeHasUnread(assistantId)

    fun markViewed(assistantId: Uuid) {
        viewModelScope.launch {
            momentRepository.markViewed(assistantId)
        }
    }

    fun updateCover(assistantId: Uuid, coverUri: String) {
        viewModelScope.launch {
            momentRepository.updateCover(assistantId, coverUri)
        }
    }

    fun postUserMoment(assistantId: Uuid, content: String, imageUris: List<String>) {
        if (content.isBlank() && imageUris.isEmpty()) return
        viewModelScope.launch {
            momentRepository.postUserMoment(assistantId, content, imageUris)
        }
    }

    fun toggleUserLike(momentId: Uuid) {
        viewModelScope.launch {
            momentRepository.toggleUserLike(momentId)
        }
    }

    fun deleteUserMoment(assistantId: Uuid, momentId: Uuid) {
        viewModelScope.launch {
            momentRepository.deleteUserMoment(assistantId, momentId)
        }
    }

    fun addComment(momentId: Uuid, content: String) {
        if (content.isBlank()) return
        viewModelScope.launch {
            momentRepository.addUserComment(momentId, content)
        }
    }

    fun processDue(
        assistantId: Uuid,
        assistant: Assistant,
        conversation: Conversation,
        manual: Boolean = false,
    ) {
        viewModelScope.launch {
            if (_processing.value) {
                if (manual) {
                    _refreshReports.emit(MomentsRefreshReport(processingSkipped = true))
                }
                return@launch
            }
            _processing.value = true
            try {
                val generationConversation = conversationRepository.getConversationById(conversation.id) ?: conversation
                val now = System.currentTimeMillis()
                val moments = if (manual) {
                    momentRepository.getRefreshUserMoments(assistantId, limit = 3)
                } else {
                    momentRepository.getDueUserMoments(assistantId, now, limit = 3)
                }
                val comments = if (manual) {
                    momentRepository.getRefreshUserComments(assistantId, limit = 3)
                } else {
                    momentRepository.getDueUserComments(assistantId, now, limit = 3)
                }
                val outcomes = buildList {
                    moments.forEach { moment ->
                        add(processDueMoment(moment, assistant, generationConversation))
                    }
                    comments.forEach { comment ->
                        add(processDueComment(comment, assistant, generationConversation))
                    }
                }
                if (manual) {
                    _refreshReports.emit(
                        MomentsRefreshReport(
                            candidateCount = outcomes.size,
                            completedCount = outcomes.count { it.completed },
                            emptyTextCount = outcomes.count { it.issue == MomentsProcessIssue.EMPTY_TEXT },
                            invalidResponseCount = outcomes.count { it.issue == MomentsProcessIssue.INVALID_RESPONSE },
                            modelUnavailableCount = outcomes.count { it.issue == MomentsProcessIssue.MODEL_UNAVAILABLE },
                            persistenceFailureCount = outcomes.count { it.issue == MomentsProcessIssue.PERSISTENCE_FAILED },
                            generationFailureCount = outcomes.count { it.issue == MomentsProcessIssue.GENERATION_FAILED },
                            noVisibleCommentCount = outcomes.count { it.issue == MomentsProcessIssue.NO_VISIBLE_COMMENT },
                            ocrNotConfiguredAfterVisionFailureCount = outcomes.count {
                                it.issue == MomentsProcessIssue.OCR_NOT_CONFIGURED_AFTER_VISION_FAILURE
                            },
                            ocrNotConfiguredWithoutVisionCount = outcomes.count {
                                it.issue == MomentsProcessIssue.OCR_NOT_CONFIGURED_WITHOUT_VISION
                            },
                            ocrFailedCount = outcomes.count { it.issue == MomentsProcessIssue.OCR_FAILED },
                            ocrFailureDetails = outcomes.mapNotNull { outcome ->
                                outcome.detail.takeIf { outcome.issue == MomentsProcessIssue.OCR_FAILED }
                            }.distinct(),
                        )
                    )
                }
            } finally {
                _processing.value = false
            }
        }
    }

    private suspend fun processDueMoment(
        moment: Moment,
        assistant: Assistant,
        conversation: Conversation,
    ): MomentsProcessOutcome {
        val key = "moment:${moment.id}"
        if (!processingIds.add(key)) return MomentsProcessOutcome(MomentsProcessIssue.ALREADY_PROCESSING)
        try {
            val result = generateMomentReaction(moment, assistant, conversation)
            val reaction = when (result) {
                MomentReactionGeneration.OcrNotConfiguredAfterVisionFailure ->
                    return MomentsProcessOutcome(MomentsProcessIssue.OCR_NOT_CONFIGURED_AFTER_VISION_FAILURE)

                MomentReactionGeneration.OcrNotConfiguredWithoutVision ->
                    return MomentsProcessOutcome(MomentsProcessIssue.OCR_NOT_CONFIGURED_WITHOUT_VISION)

                is MomentReactionGeneration.OcrFailed ->
                    return MomentsProcessOutcome(MomentsProcessIssue.OCR_FAILED, result.detail)

                MomentReactionGeneration.EmptyText ->
                    return MomentsProcessOutcome(MomentsProcessIssue.EMPTY_TEXT)

                MomentReactionGeneration.InvalidResponse ->
                    return MomentsProcessOutcome(MomentsProcessIssue.INVALID_RESPONSE)

                MomentReactionGeneration.ModelUnavailable ->
                    return MomentsProcessOutcome(MomentsProcessIssue.MODEL_UNAVAILABLE)

                is MomentReactionGeneration.Ready -> result.reaction
            }
            if (!momentRepository.completeReaction(
                    momentId = moment.id,
                    liked = reaction.liked,
                    content = reaction.comment,
                    imageDescription = reaction.imageDescription,
                )) {
                return MomentsProcessOutcome(MomentsProcessIssue.ALREADY_PROCESSING)
            }
            return MomentsProcessOutcome(
                issue = reaction.comment.takeIf { it.isBlank() }?.let {
                    MomentsProcessIssue.NO_VISIBLE_COMMENT
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return MomentsProcessOutcome(MomentsProcessIssue.GENERATION_FAILED)
        } finally {
            processingIds.remove(key)
        }
    }

    private suspend fun processDueComment(
        comment: MomentComment,
        assistant: Assistant,
        conversation: Conversation,
    ): MomentsProcessOutcome {
        val key = "comment:${comment.id}"
        if (!processingIds.add(key)) return MomentsProcessOutcome(MomentsProcessIssue.ALREADY_PROCESSING)
        try {
            val moment = momentRepository.getMoment(comment.momentId)
                ?: return MomentsProcessOutcome(MomentsProcessIssue.PERSISTENCE_FAILED)
            val comments = momentRepository.getComments(moment.id)
            return when (val result = generateCommentReply(moment, comments, comment, assistant, conversation)) {
                CommentGenerationResult.EmptyText ->
                    MomentsProcessOutcome(MomentsProcessIssue.EMPTY_TEXT)

                CommentGenerationResult.ModelUnavailable ->
                    MomentsProcessOutcome(MomentsProcessIssue.MODEL_UNAVAILABLE)

                is CommentGenerationResult.Ready -> {
                    if (momentRepository.completeCommentReply(comment, result.text)) {
                        MomentsProcessOutcome()
                    } else {
                        MomentsProcessOutcome(MomentsProcessIssue.ALREADY_PROCESSING)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return MomentsProcessOutcome(MomentsProcessIssue.GENERATION_FAILED)
        } finally {
            processingIds.remove(key)
        }
    }

    private suspend fun generateMomentReaction(
        moment: Moment,
        assistant: Assistant,
        conversation: Conversation,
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
                moment = moment,
                imageDescription = moment.imageDescription.takeIf(String::isNotBlank),
                attachImages = false,
            ).toGenerationResult()
        }

        val resolved = resolveMomentsImageReaction(
            directVisionSupported = model.supportsImageInput(),
            ocrConfigured = settings.hasConfiguredVoiceCallOcr(),
            directVisionAttempt = {
                generateReactionAttempt(
                    settings = settings,
                    assistant = assistant.copy(reasoningLevel = ReasoningLevel.OFF),
                    model = model,
                    conversation = conversation,
                    moment = moment,
                    imageDescription = null,
                    attachImages = true,
                    maxTokens = 1024,
                )
            },
            runOcr = { performMomentOcr(moment.imageUris.take(MomentRepository.MAX_IMAGES)) },
            textReaction = { description ->
                generateReactionAttempt(
                    settings = settings,
                    assistant = assistant.copy(reasoningLevel = ReasoningLevel.OFF),
                    model = model,
                    conversation = conversation,
                    moment = moment,
                    imageDescription = description,
                    attachImages = false,
                    maxTokens = 1024,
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
        model: me.rerere.ai.provider.Model,
        conversation: Conversation,
        moment: Moment,
        imageDescription: String?,
        attachImages: Boolean,
        maxTokens: Int = 360,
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
            messages = listOf(UIMessage(role = MessageRole.USER, parts = parts)),
            maxTokens = maxTokens,
        )
        if (text.isBlank()) return MomentsReactionAttempt.EmptyText
        val parsed = parseMomentReaction(text) ?: return MomentsReactionAttempt.InvalidResponse
        return MomentsReactionAttempt.Ready(
            parsed.copy(imageDescription = parseImageDescriptionOutput(text).imageDescription)
        )
    }

    private suspend fun performMomentOcr(imageUris: List<String>): MomentsOcrAttempt {
        val descriptions = mutableListOf<String>()
        imageUris.forEachIndexed { index, uri ->
            var failure: OcrFailureException? = null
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

    private suspend fun generateCommentReply(
        moment: Moment,
        comments: List<MomentComment>,
        target: MomentComment,
        assistant: Assistant,
        conversation: Conversation,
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
            messages = listOf(UIMessage.user(prompt)),
            maxTokens = 360,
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
        assistant: me.rerere.rikkahub.data.model.Assistant,
        model: me.rerere.ai.provider.Model,
        conversation: Conversation,
        messages: List<UIMessage>,
        maxTokens: Int,
    ): String {
        var output = ""
        val chatHistory = trimMomentsChatHistory(
            conversation.messagesForGeneration()
                .map(UIMessage::withoutVoiceCallAudioTagsForNormalContext)
        )
        generationHandler.generateText(
            settings = settings,
            model = model,
            conversationId = conversation.id,
            sessionIdOverride = "moments-${conversation.id}",
            requestSource = "Moments",
            messages = chatHistory + messages,
            inputTransformers = chatInputTransformers + templateTransformer,
            assistant = assistant.copy(streamOutput = false),
            conversationSystemPrompt = conversation.customSystemPrompt,
            conversationContextSummary = conversation.compressedSummary,
            conversationModeInjectionIds = conversation.modeInjectionIds,
            conversationLorebookIds = conversation.lorebookIds,
            runtimeStateSystemPrompt = conversation.voiceCallSummaryPrompt(),
            memories = memoryRepository.getMemories(MemoryScope.assistant(assistant.id)),
            includeMemoriesInPrompt = assistant.enableMemory,
            tools = emptyList(),
            maxSteps = 1,
            maxTokensOverride = maxTokens,
        ).collect { chunk ->
            if (chunk is GenerationChunk.Messages) {
                output = chunk.messages.lastOrNull()?.parts?.asPlainText().orEmpty()
            }
        }
        return output
    }

    private fun parseMomentReaction(text: String): MomentsImageReaction? {
        val jsonText = text.extractJsonObject() ?: return null
        return runCatching {
            val obj = JsonInstant.parseToJsonElement(jsonText).jsonObject
            MomentsImageReaction(
                liked = obj["like"]?.jsonPrimitive?.booleanOrNull
                    ?: obj["liked"]?.jsonPrimitive?.booleanOrNull
                    ?: false,
                comment = obj["comment"]?.jsonPrimitive?.contentOrNull
                    ?: obj["reply_content"]?.jsonPrimitive?.contentOrNull
                    ?: "",
                imageDescription = parseImageDescriptionOutput(text).imageDescription,
            )
        }.getOrNull()
    }

    private fun MomentsReactionAttempt.toGenerationResult(): MomentReactionGeneration = when (this) {
        is MomentsReactionAttempt.Ready -> MomentReactionGeneration.Ready(reaction)
        MomentsReactionAttempt.EmptyText -> MomentReactionGeneration.EmptyText
        MomentsReactionAttempt.InvalidResponse -> MomentReactionGeneration.InvalidResponse
    }

    private sealed interface MomentReactionGeneration {
        data class Ready(val reaction: MomentsImageReaction) : MomentReactionGeneration
        data object EmptyText : MomentReactionGeneration
        data object InvalidResponse : MomentReactionGeneration
        data object ModelUnavailable : MomentReactionGeneration
        data object OcrNotConfiguredAfterVisionFailure : MomentReactionGeneration
        data object OcrNotConfiguredWithoutVision : MomentReactionGeneration
        data class OcrFailed(val detail: String) : MomentReactionGeneration
    }

    private sealed interface CommentGenerationResult {
        data class Ready(val text: String) : CommentGenerationResult
        data object EmptyText : CommentGenerationResult
        data object ModelUnavailable : CommentGenerationResult
    }

    private data class ParsedImageOutput(
        val visibleText: String,
        val imageDescription: String?,
    )

    private fun parseImageDescriptionOutput(text: String): ParsedImageOutput {
        val regex = Regex("\\[image_desc\\]([\\s\\S]*?)\\[/image_desc\\]", RegexOption.IGNORE_CASE)
        val imageDescription = regex.findAll(text).lastOrNull()?.groupValues?.getOrNull(1)?.trim()?.take(1000)
        val visible = text.replace(regex, "").trim()
        return ParsedImageOutput(visibleText = visible, imageDescription = imageDescription)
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

data class MomentsRefreshReport(
    val candidateCount: Int = 0,
    val completedCount: Int = 0,
    val emptyTextCount: Int = 0,
    val invalidResponseCount: Int = 0,
    val modelUnavailableCount: Int = 0,
    val persistenceFailureCount: Int = 0,
    val generationFailureCount: Int = 0,
    val noVisibleCommentCount: Int = 0,
    val ocrNotConfiguredAfterVisionFailureCount: Int = 0,
    val ocrNotConfiguredWithoutVisionCount: Int = 0,
    val ocrFailedCount: Int = 0,
    val ocrFailureDetails: List<String> = emptyList(),
    val processingSkipped: Boolean = false,
)

private enum class MomentsProcessIssue {
    EMPTY_TEXT,
    INVALID_RESPONSE,
    MODEL_UNAVAILABLE,
    PERSISTENCE_FAILED,
    GENERATION_FAILED,
    NO_VISIBLE_COMMENT,
    OCR_NOT_CONFIGURED_AFTER_VISION_FAILURE,
    OCR_NOT_CONFIGURED_WITHOUT_VISION,
    OCR_FAILED,
    ALREADY_PROCESSING,
}

private data class MomentsProcessOutcome(
    val issue: MomentsProcessIssue? = null,
    val detail: String? = null,
) {
    val completed: Boolean
        get() = issue == null || issue == MomentsProcessIssue.NO_VISIBLE_COMMENT
}

internal data class MomentsImageReaction(
    val liked: Boolean,
    val comment: String,
    val imageDescription: String? = null,
)

internal sealed interface MomentsReactionAttempt {
    data class Ready(val reaction: MomentsImageReaction) : MomentsReactionAttempt
    data object EmptyText : MomentsReactionAttempt
    data object InvalidResponse : MomentsReactionAttempt
}

internal sealed interface MomentsOcrAttempt {
    data class Success(val description: String) : MomentsOcrAttempt
    data class Failed(val detail: String) : MomentsOcrAttempt
}

internal sealed interface MomentsImageReactionResolution {
    data class Ready(val reaction: MomentsImageReaction) : MomentsImageReactionResolution
    data object OcrNotConfiguredAfterVisionFailure : MomentsImageReactionResolution
    data object OcrNotConfiguredWithoutVision : MomentsImageReactionResolution
    data class OcrFailed(val detail: String) : MomentsImageReactionResolution
    data object EmptyText : MomentsImageReactionResolution
    data object InvalidResponse : MomentsImageReactionResolution
}

internal suspend fun resolveMomentsImageReaction(
    directVisionSupported: Boolean,
    ocrConfigured: Boolean,
    directVisionAttempt: suspend () -> MomentsReactionAttempt,
    runOcr: suspend () -> MomentsOcrAttempt,
    textReaction: suspend (description: String) -> MomentsReactionAttempt,
): MomentsImageReactionResolution {
    var directVisionFailed = false
    if (directVisionSupported) {
        val direct = try {
            directVisionAttempt()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        when (direct) {
            is MomentsReactionAttempt.Ready -> return MomentsImageReactionResolution.Ready(direct.reaction)
            MomentsReactionAttempt.EmptyText, MomentsReactionAttempt.InvalidResponse, null ->
                directVisionFailed = true
        }
    }

    if (!ocrConfigured) {
        return if (directVisionFailed) {
            MomentsImageReactionResolution.OcrNotConfiguredAfterVisionFailure
        } else {
            MomentsImageReactionResolution.OcrNotConfiguredWithoutVision
        }
    }

    val ocr = try {
        runOcr()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        MomentsOcrAttempt.Failed(error.message ?: "Standalone OCR failed without additional details.")
    }
    val description = when (ocr) {
        is MomentsOcrAttempt.Failed -> return MomentsImageReactionResolution.OcrFailed(ocr.detail)
        is MomentsOcrAttempt.Success -> ocr.description.trim().takeIf(String::isNotBlank)
            ?: return MomentsImageReactionResolution.OcrFailed("OCR returned no image description.")
    }

    return when (val reaction = textReaction(description)) {
        is MomentsReactionAttempt.Ready -> MomentsImageReactionResolution.Ready(
            reaction.reaction.copy(
                imageDescription = reaction.reaction.imageDescription
                    ?.takeIf(String::isNotBlank)
                    ?: description.take(1000),
            )
        )
        MomentsReactionAttempt.EmptyText -> MomentsImageReactionResolution.EmptyText
        MomentsReactionAttempt.InvalidResponse -> MomentsImageReactionResolution.InvalidResponse
    }
}

internal fun String.extractJsonObject(): String? {
    val imageDescriptionBlock = Regex("\\[image_desc\\][\\s\\S]*?(?:\\[/image_desc\\]|$)", RegexOption.IGNORE_CASE)
    val cleaned = imageDescriptionBlock.replace(this, "")
        .replace("```json", "", ignoreCase = true)
        .replace("```", "")

    var start = 0
    while (start < cleaned.length) {
        if (cleaned[start] != '{') {
            start++
            continue
        }
        val end = cleaned.findBalancedJsonEnd(start)
        if (end == null) {
            start++
            continue
        }
        val candidate = cleaned.substring(start, end + 1)
        if (runCatching { JsonInstant.parseToJsonElement(candidate).jsonObject }.isSuccess) {
            return candidate
        }
        start++
    }
    return null
}

private fun String.findBalancedJsonEnd(start: Int): Int? {
    var depth = 0
    var inString = false
    var escaped = false
    for (index in start until length) {
        val char = this[index]
        if (inString) {
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == '"' -> inString = false
            }
            continue
        }
        when (char) {
            '"' -> inString = true
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return index
            }
        }
    }
    return null
}

internal fun Settings.hasConfiguredVisionOcrModel(): Boolean = hasConfiguredVoiceCallOcr()

internal fun trimMomentsChatHistory(
    messages: List<UIMessage>,
    maxMessages: Int = 20,
): List<UIMessage> {
    if (maxMessages <= 0 || messages.isEmpty()) return emptyList()
    if (messages.size <= maxMessages) return messages

    val minStart = messages.size - maxMessages
    for (startIndex in minStart..messages.lastIndex) {
        if (messages.isSafeMomentsUserTurnBoundary(startIndex)) {
            return messages.subList(startIndex, messages.size)
        }
    }
    return emptyList()
}

@Suppress("DEPRECATION")
private fun List<UIMessage>.isSafeMomentsUserTurnBoundary(startIndex: Int): Boolean {
    val candidate = this[startIndex]
    if (candidate.role != MessageRole.USER || candidate.parts.any { it is UIMessagePart.ToolResult }) {
        return false
    }

    val openIdsBefore = mutableSetOf<String>()
    var openAnonymousBefore = 0
    for (i in 0 until startIndex) {
        for (part in this[i].parts) {
            when (part) {
                is UIMessagePart.Tool -> {
                    if (!part.isExecuted) {
                        if (part.toolCallId.isNotBlank()) openIdsBefore.add(part.toolCallId) else openAnonymousBefore++
                    } else {
                        if (part.toolCallId.isNotBlank()) openIdsBefore.remove(part.toolCallId) else if (openAnonymousBefore > 0) openAnonymousBefore--
                    }
                }

                is UIMessagePart.ToolCall -> {
                    if (part.toolCallId.isNotBlank()) openIdsBefore.add(part.toolCallId) else openAnonymousBefore++
                }

                is UIMessagePart.ToolResult -> {
                    if (part.toolCallId.isNotBlank()) openIdsBefore.remove(part.toolCallId) else if (openAnonymousBefore > 0) openAnonymousBefore--
                }

                else -> Unit
            }
        }
    }

    if (openIdsBefore.isEmpty() && openAnonymousBefore == 0) return true

    var openAnonymousInSuffix = 0
    for (i in startIndex..lastIndex) {
        val message = this[i]
        var hasToolResultPart = false
        for (part in message.parts) {
            when (part) {
                is UIMessagePart.Tool -> {
                    if (!part.isExecuted) {
                        if (part.toolCallId.isBlank()) openAnonymousInSuffix++
                    } else if (part.toolCallId.isNotBlank()) {
                        if (part.toolCallId in openIdsBefore) return false
                    } else if (openAnonymousInSuffix > 0) {
                        openAnonymousInSuffix--
                    } else {
                        return false
                    }
                }

                is UIMessagePart.ToolCall -> {
                    if (part.toolCallId.isBlank()) openAnonymousInSuffix++
                }

                is UIMessagePart.ToolResult -> {
                    hasToolResultPart = true
                    if (part.toolCallId.isNotBlank()) {
                        if (part.toolCallId in openIdsBefore) return false
                    } else if (openAnonymousInSuffix > 0) {
                        openAnonymousInSuffix--
                    } else {
                        return false
                    }
                }

                else -> Unit
            }
        }
        if (message.role == MessageRole.TOOL && !hasToolResultPart) {
            if (openAnonymousInSuffix > 0) {
                openAnonymousInSuffix--
            } else {
                return false
            }
        }
    }
    return true
}
