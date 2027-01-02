package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart

internal const val INLINE_TRANSLATION_PROMPT =
    "[系统提示 · 非用户发言] 普通回复使用外文或包含完整外文句子时，在正文末尾附上 <zh_trans>自然中文译文</zh_trans>。" +
        "只翻译含外文的段落，按正文出现顺序逐段写出对应译文，不复述纯中文段落。" +
        "多段译文之间留一个空行，保留 Markdown 格式。" +
        "纯中文回复严禁输出该标签。代码、网址和零散外文词汇无需翻译。" +
        "发外文语音条时将对应中文译文填入 text_to_speech 的 segments[].translation，禁止把译文或标签写进朗读文本。"

private const val WHOLE_TRANSLATION_PROMPT =
    "[系统提示 · 非用户发言] 普通回复使用外文或包含完整外文句子时，在正文末尾附上 <zh_trans>自然中文译文</zh_trans>。" +
        "译文须与正文逐段一一对应，保留相同的换行、段落间空行和 Markdown 格式，不合并或拆分段落。" +
        "混合语言中的中文段落原样保留，表情包前后的文字分段对应，不重复表情包标记。" +
        "纯中文回复严禁输出该标签。代码、网址和零散外文词汇无需翻译。" +
        "发外文语音条时将对应中文译文填入 text_to_speech 的 segments[].translation，禁止把译文或标签写进朗读文本。"

internal fun inlineTranslationPrompt(requestSource: String, multiBubble: Boolean): String? = when {
    requestSource != "Normal" -> null
    multiBubble -> INLINE_TRANSLATION_PROMPT
    else -> WHOLE_TRANSLATION_PROMPT
}

private const val OPEN = "<zh_trans>"
private const val CLOSE = "</zh_trans>"

// Only the suffix is protocol data. Preserve quoted examples and metadata on individual provider parts.
internal fun UIMessage.extractInlineTranslation(): UIMessage {
    if (role != MessageRole.ASSISTANT || parts.none { it is UIMessagePart.Text && '<' in it.text }) return this
    val raw = parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    val opening = raw.lastIndexOf(OPEN, ignoreCase = true)
    val start = if (opening >= 0) opening else {
        val tail = raw.lastIndexOf('<')
        if (tail < 0 || raw.length - tail >= OPEN.length || !OPEN.startsWith(raw.substring(tail), true)) return this
        tail
    }
    if (raw.getOrNull(start - 1) == '`' || raw.getOrNull(start - 1) == '\\') return this
    val end = raw.indexOf(CLOSE, start + OPEN.length, ignoreCase = true)
    if (end >= 0 && raw.substring(end + CLOSE.length).isNotBlank()) return this
    val translation = if (end >= 0) raw.substring(start + OPEN.length, end).trim() else ""
    var remaining = raw.substring(0, start).trimEnd().length
    val visible = parts.map { part ->
        if (part !is UIMessagePart.Text) return@map part
        val text = part.text.take(remaining)
        remaining -= text.length
        if (text.length == part.text.length) part else part.copy(text = text)
    }
    return copy(
        parts = visible,
        annotations = annotations.filterNot { it is UIMessageAnnotation.InlineTranslation } +
            listOfNotNull(translation.takeIf { it.isNotBlank() }?.let { UIMessageAnnotation.InlineTranslation(it) }),
    )
}
