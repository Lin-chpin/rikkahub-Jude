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
    val firstDate: String? = null,
    val lastDate: String? = null,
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
            compressionContextNodeIds == snapshot.resultNodeIds)
    } == true

fun Conversation.withCompressionUndoSnapshotFrom(previous: Conversation): Conversation {
    require(id == previous.id)
    val covered = compressionContextNodeIds
    val loaded = messageNodes.filter { it.id in covered }
    val byId = loaded.associateBy { it.id }
    val old = previous.compressionUndoSnapshot.takeIf { hasUnloadedCompressedNodes }
    // Reuse fingerprints for unloaded rows. The storage order matters when an active
    // card between two compressed runs is finally archived.
    val order = if (hasUnloadedCompressedNodes) {
        (storedNodeOrder + loaded.map { it.id }).distinct().filter { it in covered }
    } else loaded.map { it.id }
    val hashes = order.associateWith { key ->
        byId[key]?.compressionUndoFingerprint() ?: checkNotNull(old?.sourceFingerprints?.get(key))
    }
    check(hashes.keys == covered)
    val dates = loaded.map { it.currentMessage.createdAt.date.toString() } + listOfNotNull(old?.firstDate, old?.lastDate)
    return copy(compressionUndoSnapshot = CompressionUndoSnapshot(
        previousSummary = previous.compressedSummary,
        previousStateJson = previous.compressedSummaryStateJson,
        previousNodeIds = previous.compressionContextNodeIds,
        resultSummary = compressedSummary,
        resultStateJson = compressedSummaryStateJson,
        resultNodeIds = covered,
        sourceFingerprints = hashes,
        firstDate = dates.minOrNull(),
        lastDate = dates.maxOrNull(),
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
