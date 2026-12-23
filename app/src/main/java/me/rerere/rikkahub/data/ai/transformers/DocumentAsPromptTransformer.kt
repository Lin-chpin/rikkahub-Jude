package me.rerere.rikkahub.data.ai.transformers

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import java.io.File
import java.util.Locale

internal const val MAX_INLINE_HISTORICAL_DOC_BYTES = 16 * 1024L
internal const val HISTORICAL_DOC_FULL_USER_TURNS = 2

internal fun shouldFoldHistoricalDocument(
    messageIndex: Int,
    messages: List<UIMessage>,
    fileSizeBytes: Long,
): Boolean {
    if (fileSizeBytes <= MAX_INLINE_HISTORICAL_DOC_BYTES) return false
    var newerUserTurns = 0
    var hasAssistantReplyAfter = false
    for (index in messageIndex + 1 until messages.size) {
        when (messages[index].role) {
            MessageRole.USER -> newerUserTurns++
            MessageRole.ASSISTANT -> hasAssistantReplyAfter = true
            else -> Unit
        }
    }
    return hasAssistantReplyAfter && newerUserTurns >= HISTORICAL_DOC_FULL_USER_TURNS
}

internal fun formatDocumentSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

object DocumentAsPromptTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return withContext(Dispatchers.IO) {
            messages.mapIndexed { index, message ->
                message.copy(
                    parts = message.parts.toMutableList().apply {
                        val documents = filterIsInstance<UIMessagePart.Document>()
                        if (documents.isNotEmpty()) {
                            documents.forEach { document ->
                                val fileSize = documentFileSize(document)
                                val prompt = if (fileSize != null && shouldFoldHistoricalDocument(index, messages, fileSize)) {
                                    "[历史大文档已折叠：${document.fileName}（约 ${formatDocumentSize(fileSize)}）；前文已完成分析，如需重看请重新发送]"
                                } else {
                                    val content = readDocumentContent(document)
                                    """
                  ## user sent a file: ${document.fileName}
                  <content>
                  ```
                  $content
                  ```
                  </content>
                  """.trimMargin()
                                }
                                add(0, UIMessagePart.Text(prompt))
                            }
                        }
                    }
                )
            }
        }
    }

    private fun documentFileSize(document: UIMessagePart.Document): Long? =
        runCatching { document.url.toUri().toFile() }
            .getOrNull()
            ?.takeIf { it.exists() && it.isFile }
            ?.length()

    private fun parsePdfAsText(file: File): String {
        return PdfParser.parserPdf(file)
    }

    private fun parseDocxAsText(file: File): String {
        return DocxParser.parse(file)
    }

    private fun parsePptxAsText(file: File): String {
        return PptxParser.parse(file)
    }

    private fun parseEpubAsText(file: File): String {
        return EpubParser.parse(file)
    }

    private fun readDocumentContent(document: UIMessagePart.Document): String {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull()
            ?: return "[ERROR, invalid file uri: ${document.fileName}]"
        if (!file.exists() || !file.isFile) {
            return "[ERROR, file not found: ${document.fileName}]"
        }
        return runCatching {
            when (document.mime) {
                "application/pdf" -> parsePdfAsText(file)
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> parseDocxAsText(file)
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> parsePptxAsText(file)
                "application/epub+zip" -> parseEpubAsText(file)
                else -> file.readText()
            }
        }.getOrElse {
            "[ERROR, failed to read file: ${document.fileName}]"
        }
    }
}
