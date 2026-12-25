package me.rerere.rikkahub.data.files

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import kotlinx.serialization.json.*
import me.rerere.document.DocParser
import me.rerere.document.DocxParser
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.data.model.normalizeStickerGroupName
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class StickerBatch(val items: List<Sticker>, val invalid: Int) {
    fun newItems(existing: List<Sticker>): List<Sticker> {
        val urls = existing.mapTo(hashSetOf()) { it.url.toHttpUrlOrNull()?.toString() }
        return items.filter { urls.add(it.url.toHttpUrlOrNull()?.toString()) }
    }
}

private val urlPattern = Regex("""https?://[^\s|<>"，。；、：]+""", RegexOption.IGNORE_CASE)
private const val punctuation = "*#|:：-—–,，;；。！、()（）[]【】<>《》\"“”"

internal fun validStickerUrl(value: String): Boolean =
    (value.startsWith("http://", true) || value.startsWith("https://", true)) &&
        value.substringAfter("://").firstOrNull() !in listOf(null, '/', '?', '#') &&
        value.none { it.isWhitespace() || it.isISOControl() || it == '\\' } &&
        value.toHttpUrlOrNull() != null

private fun String.cleanLabel() = trim { it.isWhitespace() || it in punctuation }

internal fun parseStickerBatch(raw: String, extension: String): StickerBatch {
    val text = raw.removePrefix("\uFEFF")
    var invalid = 0
    val stickers = mutableListOf<Sticker>()

    fun add(url: String, description: String, group: String? = null) {
        if (!validStickerUrl(url) || description.isBlank()) invalid++
        else stickers.add(Sticker(url = url, description = description, group = normalizeStickerGroupName(group)))
    }

    if (extension == "json") {
        for (item in Json.parseToJsonElement(text).jsonArray) {
            fun field(name: String) = ((item as? JsonObject)?.get(name) as? JsonPrimitive)
                ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotBlank() }
            val label = listOf("description", "desc", "name", "title").firstNotNullOfOrNull(::field)
            add(field("url").orEmpty(), label.orEmpty(), field("group"))
        }
    } else {
        if (extension == "docx") {
            require(!text.startsWith("Error parsing DOCX file:") &&
                !text.startsWith("Error parsing document XML:") &&
                !text.startsWith("Unable to find document content in DOCX file"))
        }
        for (rawLine in text.lineSequence()) {
            val line = rawLine.replace('\t', ' ').filterNot { it.isISOControl() }.trim()
            if (line.isBlank()) continue
            val match = urlPattern.find(line)
            if (match == null || match.next() != null) {
                invalid++
                continue
            }
            val url = match.value.trimEnd { it in "*.,;!)]）】》”" }
            add(url, line.removeRange(match.range).cleanLabel())
        }
    }
    return StickerBatch(stickers, invalid)
}

internal data class StickerImportResult(
    val batch: StickerBatch,
    val suggestedGroup: String?,
    val canKeepFileGroups: Boolean,
)

internal fun suggestedStickerGroup(fileName: String): String? =
    normalizeStickerGroupName(fileName.substringBeforeLast('.'))

internal fun stickerImportResult(batch: StickerBatch, fileName: String, extension: String): StickerImportResult =
    StickerImportResult(
        batch = batch,
        suggestedGroup = suggestedStickerGroup(fileName),
        canKeepFileGroups = extension.equals("json", ignoreCase = true) &&
            batch.items.any { normalizeStickerGroupName(it.group) != null },
    )

internal fun readStickerFile(context: Context, uri: Uri): StickerImportResult {
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: uri.lastPathSegment.orEmpty()
    val extension = name.substringAfterLast('.').lowercase()
    require(extension in setOf("doc", "docx", "json", "txt"))
    val text = requireNotNull(resolver.openInputStream(uri)).use { stream ->
        if (extension == "doc" || extension == "docx") {
            val file = File.createTempFile("stickers-", ".$extension", context.cacheDir)
            try {
                file.outputStream().use { stream.copyTo(it) }
                if (extension == "docx") DocxParser.parseWithLinks(file) else DocParser.parse(file)
            } finally {
                file.delete()
            }
        } else stream.bufferedReader(Charsets.UTF_8).readText()
    }
    return stickerImportResult(parseStickerBatch(text, extension), name, extension)
}
