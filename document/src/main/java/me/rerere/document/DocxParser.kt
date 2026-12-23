package me.rerere.document

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import java.util.zip.ZipFile

private data class ListInfo(
    val level: Int,
    val isNumbered: Boolean,
    val number: Int
)

private data class ParagraphProperties(
    val listInfo: ListInfo?,
    val headingLevel: Int
)

object DocxParser {
    fun parse(file: File): String {
        return try {
            file.inputStream().use { fileInputStream ->
                ZipInputStream(fileInputStream).use { zipStream ->
                    var entry = zipStream.nextEntry
                    while (entry != null) {
                        if (entry.name == "word/document.xml") {
                            return parseDocumentXml(zipStream)
                        }
                        entry = zipStream.nextEntry
                    }
                    "Unable to find document content in DOCX file"
                }
            }
        } catch (e: Exception) {
            "Error parsing DOCX file: ${e.message}"
        }
    }

    // 仅在导入清单时展开超链接，不改变文档问答的 Markdown 输出。
    fun parseWithLinks(file: File): String = ZipFile(file).use { archive ->
        val rels = archive.getEntry("word/_rels/document.xml.rels")
        val links = mutableMapOf<String, String>()
        if (rels != null) archive.getInputStream(rels).use { input ->
            val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
            parser.setInput(input, "UTF-8")
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG || parser.name != "Relationship") continue
                val id = parser.getAttributeValue(null, "Id") ?: continue
                val target = parser.getAttributeValue(null, "Target") ?: continue
                if (parser.getAttributeValue(null, "Type")?.endsWith("/hyperlink") == true) links[id] = target
            }
        }
        val entry = requireNotNull(archive.getEntry("word/document.xml"))
        archive.getInputStream(entry).use { parseDocumentXml(it, links) }
    }

    private fun parseDocumentXml(inputStream: InputStream, links: Map<String, String>? = null): String {
        return try {
            val factory = XmlPullParserFactory.newInstance()
            factory.isNamespaceAware = true
            val parser = factory.newPullParser()
            parser.setInput(inputStream, "UTF-8")

            val result = StringBuilder()
            var inBody = false

            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "body" -> inBody = true
                            "p" -> if (inBody) processParagraph(parser, result, links)
                            "tbl" -> if (inBody) processTable(parser, result, links)
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "body") inBody = false
                    }
                }
                parser.next()
            }

            result.toString().trim()
        } catch (e: Exception) {
            "Error parsing document XML: ${e.message}"
        }
    }

    private fun processParagraph(parser: XmlPullParser, result: StringBuilder, links: Map<String, String>?) {
        if (links != null) {
            result.appendLine(extractCellParagraphText(parser, links))
            return
        }
        val paragraphStartDepth = parser.depth
        val paragraphContent = StringBuilder()
        var listInfo: ListInfo? = null
        var headingLevel = 0

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "r" -> extractRunText(parser, paragraphContent)
                        "pPr" -> {
                            val props = extractParagraphProperties(parser)
                            listInfo = props.listInfo
                            headingLevel = props.headingLevel
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "p" && parser.depth == paragraphStartDepth) {
                        break
                    }
                }
            }
        }

        val paragraphText = paragraphContent.toString().trim()
        if (paragraphText.isNotBlank()) {
            when {
                listInfo != null -> {
                    val indent = "  ".repeat(listInfo.level)
                    val marker = if (listInfo.isNumbered) "${listInfo.number}. " else "- "
                    result.append("$indent$marker$paragraphText\n")
                }
                headingLevel > 0 -> {
                    val headingPrefix = "#".repeat(headingLevel)
                    result.append("$headingPrefix $paragraphText\n\n")
                }
                else -> {
                    result.append("$paragraphText\n\n")
                }
            }
        }
    }

    private fun extractRunText(parser: XmlPullParser, result: StringBuilder, plain: Boolean = false) {
        val runStartDepth = parser.depth
        var isBold = false
        var isItalic = false

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "rPr" -> {
                            val formatting = extractFormatting(parser)
                            isBold = formatting.first
                            isItalic = formatting.second
                        }
                        "tab" -> if (plain) result.append(' ')
                        "br", "cr" -> if (plain) result.appendLine()
                        "t" -> {
                            parser.next()
                            if (parser.eventType == XmlPullParser.TEXT) {
                                var text = parser.text ?: ""

                                // Apply markdown formatting
                                text = when {
                                    plain -> text
                                    isBold && isItalic -> "***$text***"
                                    isBold -> "**$text**"
                                    isItalic -> "*$text*"
                                    else -> text
                                }

                                result.append(text)
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "r" && parser.depth == runStartDepth) {
                        break
                    }
                }
            }
        }
    }

    private fun extractFormatting(parser: XmlPullParser): Pair<Boolean, Boolean> {
        val rPrStartDepth = parser.depth
        var isBold = false
        var isItalic = false

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "b" -> isBold = true
                        "i" -> isItalic = true
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "rPr" && parser.depth == rPrStartDepth) {
                        break
                    }
                }
            }
        }

        return Pair(isBold, isItalic)
    }

    private fun processTable(parser: XmlPullParser, result: StringBuilder, links: Map<String, String>?) {
        val tableStartDepth = parser.depth
        val rows = mutableListOf<List<String>>()

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "tr") {
                        val cells = extractTableRow(parser, links)
                        if (cells.isNotEmpty()) {
                            rows.add(cells)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "tbl" && parser.depth == tableStartDepth) {
                        break
                    }
                }
            }
        }

        // Convert to markdown table
        if (rows.isNotEmpty()) {
            val maxCols = rows.maxOfOrNull { it.size } ?: 0

            // Add table rows
            for ((index, row) in rows.withIndex()) {
                result.append("| ")
                for (colIndex in 0 until maxCols) {
                    val cellContent = if (colIndex < row.size) row[colIndex] else ""
                    result.append("$cellContent | ")
                }
                result.append("\n")

                // Add separator after first row (header)
                if (index == 0 && links == null) {
                    result.append("| ")
                    repeat(maxCols) {
                        result.append("--- | ")
                    }
                    result.append("\n")
                }
            }
        }
        result.append("\n")
    }

    private fun extractTableRow(parser: XmlPullParser, links: Map<String, String>?): List<String> {
        val rowStartDepth = parser.depth
        val cells = mutableListOf<String>()

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "tc") {
                        val cellText = extractCellText(parser, links)
                        cells.add(cellText)
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "tr" && parser.depth == rowStartDepth) {
                        break
                    }
                }
            }
        }

        return cells
    }

    private fun extractCellText(parser: XmlPullParser, links: Map<String, String>?): String {
        val cellStartDepth = parser.depth
        val result = StringBuilder()

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "p") {
                        val paragraphText = extractCellParagraphText(parser, links)
                        if (paragraphText.isNotBlank()) {
                            if (result.isNotEmpty()) {
                                result.append(" ")
                            }
                            result.append(paragraphText)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "tc" && parser.depth == cellStartDepth) {
                        break
                    }
                }
            }
        }

        return result.toString().trim()
    }

    private fun extractCellParagraphText(parser: XmlPullParser, links: Map<String, String>?): String {
        val paragraphStartDepth = parser.depth
        val result = StringBuilder()
        var target: String? = null
        var labelStart = 0

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "hyperlink" && links != null) {
                        labelStart = result.length
                        val index = (0 until parser.attributeCount).firstOrNull { parser.getAttributeName(it) == "id" }
                        target = index?.let { links[parser.getAttributeValue(it)] }
                    } else if (parser.name == "r") {
                        extractRunText(parser, result, plain = links != null)
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "hyperlink") {
                        target?.let {
                            if (result.substring(labelStart).trim() != it) result.append(" ").append(it).append(" ")
                        }
                        target = null
                    }
                    if (parser.name == "p" && parser.depth == paragraphStartDepth) {
                        break
                    }
                }
            }
        }

        return result.toString().trim()
    }

    private fun extractParagraphProperties(parser: XmlPullParser): ParagraphProperties {
        val pPrStartDepth = parser.depth
        var listLevel = 0
        var isNumbered = false
        var headingLevel = 0

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "pStyle" -> {
                            val styleVal = parser.getAttributeValue(null, "val")
                            if (styleVal?.startsWith("Heading") == true || styleVal?.startsWith("heading") == true) {
                                headingLevel = styleVal.lastOrNull()?.digitToIntOrNull() ?: 1
                            }
                        }
                        "numPr" -> {
                            val numPrStartDepth = parser.depth
                            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                                when (parser.eventType) {
                                    XmlPullParser.START_TAG -> when (parser.name) {
                                        "ilvl" -> listLevel = parser.getAttributeValue(null, "val")?.toIntOrNull() ?: 0
                                        "numId" -> isNumbered = parser.getAttributeValue(null, "val") != null
                                    }
                                    XmlPullParser.END_TAG -> {
                                        if (parser.name == "numPr" && parser.depth == numPrStartDepth) break
                                    }
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "pPr" && parser.depth == pPrStartDepth) {
                        break
                    }
                }
            }
        }

        val listInfo = if (listLevel > 0 || isNumbered) {
            ListInfo(level = listLevel, isNumbered = isNumbered, number = 1)
        } else null

        return ParagraphProperties(listInfo = listInfo, headingLevel = headingLevel)
    }
}
