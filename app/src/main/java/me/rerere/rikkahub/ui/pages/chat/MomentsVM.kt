package me.rerere.rikkahub.ui.pages.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.MomentAuthor
import me.rerere.rikkahub.data.repository.MomentEntry
import me.rerere.rikkahub.data.repository.MomentProfile
import me.rerere.rikkahub.data.repository.MomentRepository
import me.rerere.rikkahub.service.MomentsProcessIssue
import me.rerere.rikkahub.service.MomentsProcessOutcome
import me.rerere.rikkahub.service.MomentsReplyProcessor
import me.rerere.rikkahub.service.MomentsReplyScheduler
import kotlin.uuid.Uuid

class MomentsVM(
    private val momentRepository: MomentRepository,
    private val replyProcessor: MomentsReplyProcessor,
    private val replyScheduler: MomentsReplyScheduler,
    val filesManager: FilesManager,
) : ViewModel() {
    private val _processing = MutableStateFlow(false)
    val processing: StateFlow<Boolean> = _processing.asStateFlow()
    private val _refreshReports = MutableSharedFlow<MomentsRefreshReport>(extraBufferCapacity = 1)
    val refreshReports: SharedFlow<MomentsRefreshReport> = _refreshReports.asSharedFlow()

    fun observeTimeline(assistantId: Uuid): Flow<List<MomentEntry>> = momentRepository.observeTimeline(assistantId)

    fun observeProfile(assistantId: Uuid): Flow<MomentProfile> = momentRepository.observeProfile(assistantId)

    fun observeLatestUnreadAt(assistantId: Uuid): Flow<Long?> =
        momentRepository.observeLatestUnreadAt(assistantId)

    fun displayedThrough(assistantId: Uuid): StateFlow<Long> = replyProcessor.displayedThrough(assistantId)

    fun setOverlayVisible(assistantId: Uuid, visible: Boolean) {
        replyProcessor.setOverlayVisible(assistantId, visible)
    }

    fun onTimelineDisplayed(assistantId: Uuid, timeline: List<MomentEntry>) {
        val latestInteractionAt = timeline.asSequence()
            .filter { it.moment.assistantId == assistantId }
            .flatMap { entry ->
                val moment = entry.moment
                val momentInteractionAt = when {
                    moment.author == MomentAuthor.ASSISTANT -> moment.createdAt
                    moment.aiLiked || moment.aiReplyContent.isNotBlank() -> moment.repliedAt
                    else -> null
                }
                sequenceOf(momentInteractionAt).filterNotNull() + entry.comments.asSequence()
                    .filter { it.author == MomentAuthor.ASSISTANT && it.content.isNotBlank() }
                    .map { it.createdAt }
            }
            .maxOrNull() ?: return
        replyProcessor.recordDisplayedInteraction(assistantId, latestInteractionAt)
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
            replyScheduler.sync()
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
            replyScheduler.sync()
        }
    }

    fun addComment(momentId: Uuid, content: String) {
        if (content.isBlank()) return
        viewModelScope.launch {
            momentRepository.addUserComment(momentId, content)
            replyScheduler.sync()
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
            var completedReplies = false
            try {
                val outcomes = replyProcessor.processFromOverlay(assistantId, assistant, conversation, manual)
                completedReplies = outcomes.orEmpty().any { it.completed }
                if (manual) {
                    _refreshReports.emit(outcomes?.toRefreshReport() ?: MomentsRefreshReport(processingSkipped = true))
                }
            } finally {
                _processing.value = false
                replyScheduler.sync(resetBackoff = completedReplies)
            }
        }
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

private fun List<MomentsProcessOutcome>.toRefreshReport(): MomentsRefreshReport =
    MomentsRefreshReport(
        candidateCount = size,
        completedCount = count { it.completed },
        emptyTextCount = count { it.issue == MomentsProcessIssue.EMPTY_TEXT },
        invalidResponseCount = count { it.issue == MomentsProcessIssue.INVALID_RESPONSE },
        modelUnavailableCount = count { it.issue == MomentsProcessIssue.MODEL_UNAVAILABLE },
        persistenceFailureCount = count { it.issue == MomentsProcessIssue.PERSISTENCE_FAILED },
        generationFailureCount = count { it.issue == MomentsProcessIssue.GENERATION_FAILED },
        noVisibleCommentCount = count { it.issue == MomentsProcessIssue.NO_VISIBLE_COMMENT },
        ocrNotConfiguredAfterVisionFailureCount = count {
            it.issue == MomentsProcessIssue.OCR_NOT_CONFIGURED_AFTER_VISION_FAILURE
        },
        ocrNotConfiguredWithoutVisionCount = count {
            it.issue == MomentsProcessIssue.OCR_NOT_CONFIGURED_WITHOUT_VISION
        },
        ocrFailedCount = count { it.issue == MomentsProcessIssue.OCR_FAILED },
        ocrFailureDetails = mapNotNull { outcome ->
            outcome.detail.takeIf { outcome.issue == MomentsProcessIssue.OCR_FAILED }
        }.distinct(),
    )
