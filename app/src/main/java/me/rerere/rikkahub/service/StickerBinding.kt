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
import kotlin.math.ceil
import kotlin.random.Random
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

private data class StickerSlot(val ordinal: Int, val label: String, val query: String)

private fun UIMessage.newStickerSlots(previous: UIMessage?): List<StickerSlot> {
    if (role != MessageRole.ASSISTANT) return emptyList()
    // 工具续轮只考虑追加的标签，旧标签即使没有绑定也不能重新抽取。
    val oldCount = previous?.takeIf { it.id == id }?.parts?.filterIsInstance<UIMessagePart.Text>()
        ?.sumOf { stickerMarker.findAll(it.text).count() } ?: 0
    val existing = annotations.filterIsInstance<UIMessageAnnotation.Sticker>().mapTo(hashSetOf()) { it.ordinal }
    return parts.asSequence().filterIsInstance<UIMessagePart.Text>()
        .flatMap { stickerMarker.findAll(it.text) }
        .mapIndexedNotNull { index, match ->
            val query = match.groupValues[1].trim()
            if (index < oldCount || index in existing || query.isBlank()) null
            else StickerSlot(index, match.value, query)
        }.toList()
}

private const val SMALL_POOL_SIZE = 3

internal suspend fun bindStickerMessages(
    messages: List<UIMessage>,
    library: List<Sticker>,
    previous: UIMessage?,
    random: Random = Random.Default,
    lookup: suspend (Set<String>) -> Map<String, Set<String>>,
): Map<UIMessage, UIMessage> {
    val slots = messages.associateWith { it.newStickerSlots(previous) }
    val local = slots.values.flatten().map { it.query }.distinct().associateWith { localStickerMatches(it, library) }
    // 原有检索每轮至多处理三个标签，先给完全没有本地候选的标签留位置。
    val small = local.keys.filter { local.getValue(it).size < SMALL_POOL_SIZE }
        .sortedBy { local.getValue(it).size }.toSet()
    val semantic = if (small.isEmpty()) emptyMap() else lookup(small)
    val pools = local.mapValues { (query, matches) ->
        val ids = semantic[query].orEmpty()
        if (ids.isEmpty() || query !in small) matches
        else (matches + library.filter {
            it.enabled && it.id in ids && !it.contradictsStickerQuery(query)
        }).distinctBy { it.id }
    }
    val used = mutableSetOf<String>()
    return slots.mapValues { (message, pending) ->
        message.bindStickerSlots(pending, pools, used, random)
    }.filter { (old, bound) -> old !== bound }
}

private fun UIMessage.bindStickerSlots(
    slots: List<StickerSlot>,
    pools: Map<String, List<Sticker>>,
    used: MutableSet<String>,
    random: Random,
): UIMessage {
    val usedInMessage = annotations.filterIsInstance<UIMessageAnnotation.Sticker>().mapTo(hashSetOf()) { it.stickerId }
    val bindings = slots.mapNotNull { slot ->
        val candidates = pools.getValue(slot.query)
        if (candidates.isEmpty()) return@mapNotNull null
        // 跨消息去重不能挤掉本条消息尚未用过的图片。
        val available = candidates.filterNot { it.id in usedInMessage }.ifEmpty { candidates }
        val fresh = available.filterNot { it.id in used }.ifEmpty { available }
        val count = maxOf(SMALL_POOL_SIZE, ceil(fresh.size * 0.4).toInt())
        val chosen = fresh.sortedBy { it.lastUsedAt }.take(count).random(random)
        usedInMessage += chosen.id
        used += chosen.id
        UIMessageAnnotation.Sticker(chosen.id, chosen.url, slot.label, id.toString(), slot.ordinal)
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
    val changes = bindStickerMessages(state.value.currentMessages.filter { it.id in ids }, settings.stickers, tail) { queries ->
        semanticStickerMatches(settings, providers, queries, appScope, filesDir, legacyCacheDir)
    }
    if (changes.isEmpty()) return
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
