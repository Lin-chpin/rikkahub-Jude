package me.rerere.rikkahub.service

import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticLogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.GenerationHandler
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.momentPersonaName
import me.rerere.rikkahub.data.model.momentScopeId
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.Moment
import me.rerere.rikkahub.data.repository.MomentComment
import me.rerere.rikkahub.data.repository.MomentRepository
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

enum class MomentsBackgroundOutcome { COMPLETED, DEFERRED_BUSY, FAILED }

enum class MomentsInteractionType { LIKED_AND_COMMENTED, COMMENTED, LIKED, REPLIED_TO_COMMENT }

data class MomentsInteraction(
    val scopeId: Uuid,
    val conversationId: Uuid?,
    val assistantName: String,
    val type: MomentsInteractionType,
    val occurredAt: Long,
)

data class MomentsBackgroundResult(
    val outcome: MomentsBackgroundOutcome,
    val interactions: List<MomentsInteraction> = emptyList(),
    val completedCount: Int = 0,
)

internal enum class MomentsProcessIssue {
    EMPTY_TEXT,
    INVALID_RESPONSE,
    MODEL_UNAVAILABLE,
    PERSISTENCE_FAILED,
    GENERATION_FAILED,
    NO_VISIBLE_COMMENT,
    OCR_NOT_CONFIGURED_AFTER_VISION_FAILURE,
    OCR_NOT_CONFIGURED_WITHOUT_VISION,
    OCR_FAILED,
    ALREADY_HANDLED,
}

internal data class MomentsProcessOutcome(
    val issue: MomentsProcessIssue? = null,
    val detail: String? = null,
    val interaction: MomentsInteraction? = null,
) {
    val completed: Boolean
        get() = issue == null || issue == MomentsProcessIssue.NO_VISIBLE_COMMENT

    val retryableFailure: Boolean
        get() = !completed && issue != MomentsProcessIssue.ALREADY_HANDLED
}

class MomentsReplyProcessor(
    private val settingsStore: SettingsStore,
    private val momentRepository: MomentRepository,
    private val conversationRepository: ConversationRepository,
    memoryRepository: MemoryRepository,
    generationHandler: GenerationHandler,
    templateTransformer: TemplateTransformer,
    chatService: ChatService,
    private val appScope: AppScope,
    private val notifications: MomentsNotifications,
) {
    private val overlayReadState = MomentsOverlayReadState()
    private val runGate = MomentsReplyRunGate(chatService::getConversationJobs)
    private val scopeResolver = MomentsReplyScopeResolver(
        getConversation = conversationRepository::getInferenceConversation,
        getRecentConversation = { assistantId ->
            conversationRepository.getMostRecentConversationId(assistantId)
                ?.let { conversationRepository.getInferenceConversation(it) }
                ?.takeIf { it.assistantId == assistantId }
        },
        getCompatibleConversation = { assistant ->
            conversationRepository.getConversationsOfAssistant(assistant.id).first()
                .firstOrNull { it.momentScopeId(assistant) == assistant.id }
                ?.let { conversationRepository.getInferenceConversation(it.id) }
                ?.takeIf { it.assistantId == assistant.id }
        },
    )
    private val generator = MomentsReplyGenerator(
        settingsStore, momentRepository, memoryRepository, generationHandler, templateTransformer,
    )

    fun isOverlayVisible(scopeId: Uuid): Boolean = overlayReadState.isVisible(scopeId)

    fun shouldNotify(interaction: MomentsInteraction): Boolean =
        overlayReadState.notifyOrDefer(interaction)

    fun setOverlayVisible(scopeId: Uuid, visible: Boolean) {
        val viewedAt = overlayReadState.changeVisibility(scopeId, visible)
        if (visible) return
        val pending = overlayReadState.takeUndisplayed(scopeId)
        if (pending.isEmpty() && viewedAt == null) return
        appScope.launch(Dispatchers.IO) {
            notifications.publish(pending, ::shouldNotify)
            if (viewedAt != null) momentRepository.markViewed(scopeId, viewedAt)
        }
    }

    internal fun recordDisplayedInteraction(scopeId: Uuid, displayedAt: Long) =
        overlayReadState.recordDisplayed(scopeId, displayedAt)

    internal fun displayedThrough(scopeId: Uuid) = overlayReadState.displayedThrough(scopeId)

    internal suspend fun processFromOverlay(
        scopeId: Uuid,
        assistant: Assistant,
        conversation: Conversation,
        manual: Boolean,
    ): List<MomentsProcessOutcome>? = withContext(Dispatchers.IO) {
        runGate.tryRun {
            val latest = conversationRepository.getInferenceConversation(conversation.id) ?: conversation
            val scope = MomentsReplyScope(assistant, latest, latest.id)
            if (latest.momentScopeId(assistant) != scopeId) return@tryRun emptyList()
            val now = System.currentTimeMillis()
            val moments = if (manual) {
                momentRepository.getRefreshUserMoments(scopeId, BATCH_LIMIT)
            } else {
                momentRepository.getDueUserMoments(scopeId, now, BATCH_LIMIT)
            }
            val comments = if (manual) {
                momentRepository.getRefreshUserComments(scopeId, BATCH_LIMIT)
            } else {
                momentRepository.getDueUserComments(scopeId, now, BATCH_LIMIT)
            }
            val results = mutableListOf<MomentsProcessOutcome>()
            try {
                moments.forEach { results.add(processMoment(it, scope) {}) }
                comments.forEach { results.add(processComment(it, scopeId, scope) {}) }
                results
            } finally {
                // Closing the overlay during generation must not lose already committed interactions.
                notifications.publish(results.mapNotNull { it.interaction }, ::shouldNotify)
            }
        }
    }

    suspend fun processBackground(): MomentsBackgroundResult =
        runGate.tryRunBackground { processBackgroundBatch() }

    private suspend fun processBackgroundBatch(): MomentsBackgroundResult {
        val results = mutableListOf<MomentsProcessOutcome>()
        val outcome = try {
            val settings = settingsStore.settingsFlow.first { !it.init }
            val scopes = mutableMapOf<Uuid, MomentsReplyScope?>()
            suspend fun resolveScope(scopeId: Uuid): MomentsReplyScope? {
                if (scopeId !in scopes) {
                    scopes[scopeId] = scopeResolver.resolve(scopeId, settings.assistants)
                }
                return scopes[scopeId]
            }

            val now = System.currentTimeMillis()
            val moments = momentRepository.getAllDueUserMoments(now, BATCH_LIMIT)
            val comments = momentRepository.getAllDueUserComments(now, BATCH_LIMIT)
            val checkBusy = runGate::checkBackgroundAllowed
            val unavailableScopeRetryAt = now + TimeUnit.MINUTES.toMillis(30)
            for (moment in moments) {
                val scope = resolveScope(moment.assistantId)
                if (scope == null) {
                    // Leave unavailable scopes pending without blocking older work from other scopes.
                    momentRepository.deferPendingMoment(moment.id, now, unavailableScopeRetryAt)
                } else {
                    val result = processMoment(moment, scope, checkBusy)
                    results += result
                    if (result.retryableFailure) {
                        // Move failed rows behind the rest of the due queue while keeping them pending.
                        val retryAt = System.currentTimeMillis() + MOMENTS_FIRST_FAILURE_RETRY_MILLIS
                        momentRepository.deferPendingMoment(moment.id, now, retryAt)
                    }
                }
            }
            for (comment in comments) {
                val moment = momentRepository.getMoment(comment.momentId) ?: continue
                val scope = resolveScope(moment.assistantId)
                if (scope == null) {
                    momentRepository.deferPendingComment(comment.id, now, unavailableScopeRetryAt)
                } else {
                    val result = processComment(comment, moment.assistantId, scope, checkBusy)
                    results += result
                    if (result.retryableFailure) {
                        val retryAt = System.currentTimeMillis() + MOMENTS_FIRST_FAILURE_RETRY_MILLIS
                        momentRepository.deferPendingComment(comment.id, now, retryAt)
                    }
                }
            }
            if (results.any { it.retryableFailure }) {
                MomentsBackgroundOutcome.FAILED
            } else {
                MomentsBackgroundOutcome.COMPLETED
            }
        } catch (_: MomentsBackgroundBusy) {
            MomentsBackgroundOutcome.DEFERRED_BUSY
        }
        return MomentsBackgroundResult(
            outcome = outcome,
            interactions = results.mapNotNull { it.interaction },
            completedCount = results.count { it.completed },
        )
    }

    private suspend fun processMoment(
        moment: Moment,
        scope: MomentsReplyScope,
        beforeRequest: suspend () -> Unit,
    ): MomentsProcessOutcome = handleGenerationFailure {
        val result = generator.generateMomentReaction(moment, scope.assistant, scope.conversation, beforeRequest)
        val reaction = when (result) {
            MomentReactionGeneration.EmptyText ->
                return@handleGenerationFailure MomentsProcessOutcome(MomentsProcessIssue.EMPTY_TEXT)
            MomentReactionGeneration.InvalidResponse ->
                return@handleGenerationFailure MomentsProcessOutcome(MomentsProcessIssue.INVALID_RESPONSE)
            MomentReactionGeneration.ModelUnavailable ->
                return@handleGenerationFailure MomentsProcessOutcome(MomentsProcessIssue.MODEL_UNAVAILABLE)
            MomentReactionGeneration.OcrNotConfiguredAfterVisionFailure ->
                return@handleGenerationFailure MomentsProcessOutcome(MomentsProcessIssue.OCR_NOT_CONFIGURED_AFTER_VISION_FAILURE)
            MomentReactionGeneration.OcrNotConfiguredWithoutVision ->
                return@handleGenerationFailure MomentsProcessOutcome(MomentsProcessIssue.OCR_NOT_CONFIGURED_WITHOUT_VISION)
            is MomentReactionGeneration.OcrFailed ->
                return@handleGenerationFailure MomentsProcessOutcome(MomentsProcessIssue.OCR_FAILED, result.detail)
            is MomentReactionGeneration.Ready -> result.reaction
        }
        val comment = reaction.comment.trim()
        val writtenAt = System.currentTimeMillis()
        if (!momentRepository.completeReaction(
                momentId = moment.id,
                liked = reaction.liked,
                content = comment,
                imageDescription = reaction.imageDescription,
                now = writtenAt,
            )) {
            return@handleGenerationFailure MomentsProcessOutcome(MomentsProcessIssue.ALREADY_HANDLED)
        }
        val type = when {
            reaction.liked && comment.isNotEmpty() -> MomentsInteractionType.LIKED_AND_COMMENTED
            comment.isNotEmpty() -> MomentsInteractionType.COMMENTED
            reaction.liked -> MomentsInteractionType.LIKED
            else -> null
        }
        MomentsProcessOutcome(
            issue = MomentsProcessIssue.NO_VISIBLE_COMMENT.takeIf { comment.isEmpty() },
            interaction = type?.let { createdInteraction(moment.assistantId, scope, it, writtenAt) },
        )
    }

    private suspend fun processComment(
        comment: MomentComment,
        scopeId: Uuid,
        scope: MomentsReplyScope,
        beforeRequest: suspend () -> Unit,
    ): MomentsProcessOutcome = handleGenerationFailure {
        val moment = momentRepository.getMoment(comment.momentId)?.takeIf { it.assistantId == scopeId }
            ?: return@handleGenerationFailure MomentsProcessOutcome(MomentsProcessIssue.ALREADY_HANDLED)
        val comments = momentRepository.getComments(moment.id)
        when (val result = generator.generateCommentReply(moment, comments, comment, scope.assistant, scope.conversation, beforeRequest)) {
            CommentGenerationResult.EmptyText -> MomentsProcessOutcome(MomentsProcessIssue.EMPTY_TEXT)
            CommentGenerationResult.ModelUnavailable -> MomentsProcessOutcome(MomentsProcessIssue.MODEL_UNAVAILABLE)
            is CommentGenerationResult.Ready -> {
                val writtenAt = maxOf(System.currentTimeMillis(), comment.createdAt + 1)
                if (!momentRepository.completeCommentReply(comment, result.text, writtenAt)) {
                    return@handleGenerationFailure MomentsProcessOutcome(MomentsProcessIssue.ALREADY_HANDLED)
                }
                MomentsProcessOutcome(
                    interaction = createdInteraction(scopeId, scope, MomentsInteractionType.REPLIED_TO_COMMENT, writtenAt),
                )
            }
        }
    }

    private fun createdInteraction(
        scopeId: Uuid,
        scope: MomentsReplyScope,
        type: MomentsInteractionType,
        writtenAt: Long,
    ): MomentsInteraction = MomentsInteraction(
        scopeId = scopeId,
        conversationId = scope.notificationConversationId,
        assistantName = scope.conversation.momentPersonaName(scope.assistant),
        type = type,
        occurredAt = writtenAt,
    )

    private suspend fun handleGenerationFailure(block: suspend () -> MomentsProcessOutcome): MomentsProcessOutcome =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiagnosticLogStore.record(DiagnosticEventKind.MOMENTS_REPLY, mapOf(
                DiagnosticField.EXCEPTION_TYPES to DiagnosticLogStore.exceptionTypes(error),
            ))
            MomentsProcessOutcome(MomentsProcessIssue.GENERATION_FAILED)
        }

    private companion object {
        const val BATCH_LIMIT = 3
    }
}
