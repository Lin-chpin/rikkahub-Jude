package me.rerere.rikkahub.service

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.data.model.canSuggestStickers
import kotlin.uuid.Uuid

internal val stickerMarker = Regex("""\[表情[:：]\s*([^\]\r\n]{1,100})]""")

// 标签作为独立文本块追加，保留正文的 Markdown、引用和附件。手写标签也占序号，但不自动绑定。
internal fun UIMessage.withUserStickers(stickers: List<Sticker>): UIMessage {
    if (stickers.isEmpty() || role != MessageRole.USER) return this
    val body = parts.filterNot { it is UIMessagePart.Text && it.text.isBlank() }
    val offset = body.filterIsInstance<UIMessagePart.Text>().sumOf { stickerMarker.findAll(it.text).count() }
    val selected = stickers.mapIndexed { index, sticker ->
        val text = sticker.description.replace(']', '］').replace('\r', ' ').replace('\n', ' ').trim()
        val short = text.take(100).dropLastWhile { it.isHighSurrogate() }.ifBlank { "表情" }
        UIMessageAnnotation.Sticker(sticker.id, sticker.url, "[表情:$short]", id.toString(), offset + index)
    }
    return copy(parts = body + selected.map { UIMessagePart.Text(it.label) }, annotations = annotations + selected)
}

internal fun UIMessage.bindStickers(
    library: List<Sticker>,
    used: MutableSet<String>,
    previous: UIMessage? = null,
    unmatched: MutableSet<String>? = null,
    semantic: Map<String, Set<String>> = emptyMap(),
): UIMessage {
    if (role != MessageRole.ASSISTANT) return this
    // 审批后工具续轮可追加到同一个助手消息。旧标签即使当时没有匹配也不能重新抽取。
    val oldCount = previous?.takeIf { it.id == id }?.parts?.filterIsInstance<UIMessagePart.Text>()
        ?.sumOf { stickerMarker.findAll(it.text).count() } ?: 0
    val existing = annotations.filterIsInstance<UIMessageAnnotation.Sticker>()
    var ordinal = 0
    val bindings = mutableListOf<UIMessageAnnotation.Sticker>()
    for (part in parts.filterIsInstance<UIMessagePart.Text>()) {
        for (match in stickerMarker.findAll(part.text)) {
            val position = ordinal++
            if (position < oldCount || existing.any { it.ordinal == position }) continue
            val label = match.value
            val query = match.groupValues[1].trim()
            val candidates = if (semantic.isEmpty()) localStickerMatches(query, library)
                else library.filter { it.enabled && it.id in semantic[query].orEmpty() }
            if (candidates.isEmpty()) {
                if (query.isNotBlank()) unmatched?.add(query)
                continue
            }
            val fresh = candidates.filterNot { it.id in used }.ifEmpty { candidates }
            val oldest = fresh.minOf { it.lastUsedAt }
            val chosen = fresh.filter { it.lastUsedAt == oldest }.random()
            used += chosen.id
            bindings += UIMessageAnnotation.Sticker(chosen.id, chosen.url, label, id.toString(), position)
        }
    }
    return if (bindings.isEmpty()) this else copy(annotations = annotations + bindings)
}

internal suspend fun ConversationSession.bindNewStickers(
    job: Job, store: SettingsStore, previous: Set<Uuid>, tail: UIMessage?, generated: List<UIMessage>,
    assistantId: Uuid,
    providers: ProviderManager,
    appScope: CoroutineScope,
    filesDir: File? = null,
    legacyCacheDir: File? = null,
) {
    val ids = generated.filter { message ->
        message.role == MessageRole.ASSISTANT && (message.id !in previous || message.id == tail?.id) &&
            message.parts.any { it is UIMessagePart.Text && it.text.contains("[表情") }
    }.mapTo(hashSetOf()) { it.id }
    if (ids.isEmpty()) return
    val settings = store.settingsFlowRaw.first()
    val assistant = settings.assistants.find { it.id == assistantId } ?: return
    if (!assistant.canSuggestStickers(settings.stickers)) return
    val used = mutableSetOf<String>()
    val unmatched = linkedSetOf<String>()
    val local = state.value.currentMessages.filter { it.id in ids }
        .associateWith { it.bindStickers(settings.stickers, used, tail, unmatched) }
    val semantic = semanticStickerMatches(settings, providers, unmatched, appScope, filesDir, legacyCacheDir)
    val changes = (if (semantic.isEmpty()) local else local.mapValues { (_, message) ->
        message.bindStickers(settings.stickers, used, tail, semantic = semantic)
    }).filter { (old, bound) -> old !== bound }
    if (used.isEmpty()) return
    val applied = mutableSetOf<String>()
    updateGenerationState(job) { current ->
        current.copy(messageNodes = current.messageNodes.map { node ->
            if (node.currentMessage.id !in ids) return@map node
            val bound = changes[node.currentMessage] ?: return@map node
            applied += bound.annotations.drop(node.currentMessage.annotations.size)
                .filterIsInstance<UIMessageAnnotation.Sticker>().map { it.stickerId }
            node.copy(messages = node.messages.toMutableList().apply { set(node.selectIndex, bound) })
        })
    }
    if (applied.isEmpty()) return
    val now = System.currentTimeMillis()
    try {
        store.update { latest ->
            latest.copy(stickers = latest.stickers.map {
                if (it.id in applied) it.copy(lastUsedAt = maxOf(now, it.lastUsedAt)) else it
            })
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: java.io.IOException) {
        // 使用时间只影响下次候选图片的轮换，不能因偏好写入失败而丢弃已经生成的回复。
    }
}
