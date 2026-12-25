package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import me.rerere.rikkahub.utils.JsonInstant
import java.security.MessageDigest
import kotlin.uuid.Uuid

@Serializable
data class CompressionUndoSnapshot(
    val previousSummary: String?,
    val previousStateJson: String?,
    val previousNodeIds: Set<Uuid>,
    val resultSummary: String?,
    val resultStateJson: String?,
    val resultNodeIds: Set<Uuid>,
    val sourceFingerprints: Map<Uuid, String>,
    val memoryChanges: List<CompressionMemoryUndoChange> = emptyList(),
    val memoryRollbackPending: Boolean = false,
)

@Serializable
sealed interface CompressionMemoryUndoChange {
    @Serializable
    @SerialName("LONG_TERM")
    data class LongTerm(
        val scopeOwnerId: String,
        val memoryId: Int,
        val beforeContent: String?,
        val afterContent: String,
    ) : CompressionMemoryUndoChange

    @Serializable
    @SerialName("EMERGENT")
    data class Emergent(
        val lorebookId: Uuid,
        val entryId: Uuid,
        val createdLorebook: Boolean,
        val boundToAssistantId: Uuid?,
        val boundToConversationId: Uuid?,
        val beforeEntry: PromptInjection.RegexInjection?,
        val afterEntry: PromptInjection.RegexInjection,
        val createdBookWithoutEntries: Lorebook? = null,
    ) : CompressionMemoryUndoChange
}

val Conversation.canUndoCompression: Boolean
    get() = compressionUndoSnapshot?.let { snapshot ->
        snapshot.memoryRollbackPending || (compressedSummary == snapshot.resultSummary &&
            compressedSummaryStateJson == snapshot.resultStateJson &&
            activeCompressedMessageNodeIds == snapshot.resultNodeIds)
    } == true

fun Conversation.withCompressionUndoSnapshotFrom(previous: Conversation): Conversation {
    require(id == previous.id)
    val covered = activeCompressedMessageNodeIds
    return copy(compressionUndoSnapshot = CompressionUndoSnapshot(
        previousSummary = previous.compressedSummary,
        previousStateJson = previous.compressedSummaryStateJson,
        previousNodeIds = previous.activeCompressedMessageNodeIds,
        resultSummary = compressedSummary,
        resultStateJson = compressedSummaryStateJson,
        resultNodeIds = covered,
        sourceFingerprints = messageNodes.filter { it.id in covered }.associate { it.id to it.compressionUndoFingerprint() },
    ))
}

// Check source contents on the action, keeping long-history hashing out of UI recomposition.
fun Conversation.undoLastCompression(): Conversation? {
    val snapshot = compressionUndoSnapshot ?: return null
    if (snapshot.memoryRollbackPending) return this
    if (!canUndoCompression) return null
    val covered = messageNodes.filter { it.id in snapshot.resultNodeIds }
    if (covered.map { it.id } != snapshot.sourceFingerprints.keys.toList() ||
        covered.any { snapshot.sourceFingerprints[it.id] != it.compressionUndoFingerprint() }
    ) return null
    return copy(
        compressedSummary = snapshot.previousSummary,
        compressedSummaryStateJson = snapshot.previousStateJson,
        compressedMessageNodeIds = snapshot.previousNodeIds,
        compressionUndoSnapshot = snapshot.takeIf { it.memoryChanges.isNotEmpty() }
            ?.copy(memoryRollbackPending = true),
    ).normalizeCompressionState()
}

private fun MessageNode.compressionUndoFingerprint(): String {
    // Include the selected alternative and call-record annotations without retaining another copy of user text.
    val source = JsonInstant.encodeToString(currentMessage)
    return MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
