package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.ui.UIMessage
import java.security.MessageDigest
import kotlin.uuid.Uuid

internal fun compressionUsageContextVersion(
    summary: String?,
    compressedNodeIds: Set<Uuid> = emptySet(),
): String? {
    val hasSummary = !summary.isNullOrBlank()
    if (!hasSummary && compressedNodeIds.isEmpty()) return null
    val context = buildString {
        // Summary-only edits/deduplication keep the same compressed node coverage,
        // so only summary presence and compressed node membership invalidate prior usage.
        append(if (hasSummary) "summary:1" else "summary:0")
        compressedNodeIds.map { it.toString() }.sorted().forEach { append('\n').append(it) }
    }
    return MessageDigest.getInstance("SHA-256").digest(context.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

internal fun UIMessage.withResponseUsage(usage: TokenUsage, contextVersion: String?): UIMessage =
    copy(usage = this.usage.merge(usage).copy(contextVersion = contextVersion))
