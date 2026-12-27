package me.rerere.rikkahub.service

import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import me.rerere.ai.provider.ProviderManager
import me.rerere.common.cache.Base64JsonKeyCodec
import me.rerere.common.cache.CacheEntry
import me.rerere.common.cache.PerKeyFileCacheStore
import me.rerere.rikkahub.data.ai.tools.McpToolSemanticSearch
import me.rerere.rikkahub.data.ai.tools.McpToolSemanticSearch.Companion.cacheRouteKey
import me.rerere.rikkahub.data.ai.tools.embeddingHash
import me.rerere.rikkahub.data.ai.tools.resolveMcpToolSemanticTarget
import me.rerere.rikkahub.data.ai.tools.vectorNorm
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Sticker

private val emotions = listOf(
    listOf("得意", "傲娇", "骄傲", "嘚瑟", "得瑟", "嚣张", "就狂", "咋滴", "神气", "自豪", "炫耀"),
    listOf("眨眼", "wink", "俏皮", "调皮", "搞怪", "坏笑", "使坏", "卖萌", "萌萌哒", "可爱"),
    listOf("撒娇", "卖萌", "萌萌哒", "贴贴", "抱抱", "抱紧", "推不开我", "求抱", "蹭蹭"),
    listOf("开心", "快乐", "大笑", "哈哈", "嘿嘿", "高兴", "兴奋", "狂喜", "笑死", "笑哭", "happy"),
    listOf("难过", "伤心", "委屈", "悲伤", "哭泣", "流泪", "呜呜", "可怜", "哭哭", "不开心", "sad"),
    listOf("生气", "愤怒", "发火", "气死", "不理你", "暴怒", "气鼓鼓", "恼火", "咬牙", "咬牙切齿", "反了你", "气坏", "揍", "angry"),
    listOf("无语", "无奈", "沉默", "白眼", "无话可说", "听不见", "不想说话"),
    listOf("好困", "困了", "困倦", "睡觉", "睡眠", "晚安", "助眠", "打哈欠", "瞌睡"),
    listOf("疲惫", "好累", "累了", "无力", "躺平", "没力气", "瘫倒"),
    listOf("惊讶", "震惊", "纳尼", "吃惊", "惊呆", "不敢相信"),
    listOf("疑惑", "困惑", "不解", "好懵", "懵逼", "问号", "什么情况"),
    listOf("想你", "思念", "想念", "舍不得", "别走", "不要离开", "补药离开"),
    listOf("亲亲", "亲死", "芹芹", "飞吻", "么么", "啵啵", "亲吻", "kiss"),
    listOf("爱你", "喜欢你", "宣你", "比心", "爱心", "玫瑰花", "表白", "love"),
    listOf("你好", "打招呼", "嗨嗨", "hello", "挥手", "hi我的"),
    listOf("道歉", "对不起", "认错", "抱歉", "我错了", "搞砸"),
    listOf("害羞", "脸红", "不好意思", "羞涩"),
    listOf("谢谢", "感谢", "感恩", "多谢"),
    listOf("收到", "好的", "好哒", "没问题", "同意", "点头", "赞成"),
)

private val genericWords = setOf("一只", "一个", "一张", "表情", "的猫", "小狗", "小猫")
private val faceHoldingTerms = listOf("托腮", "托脸", "托着脸", "托下巴", "托着下巴", "撑着下巴", "捧脸", "捧着脸")
private val floatingHeartTerms = listOf("冒爱心", "冒出爱心", "冒出小爱心", "冒出心心", "冒心心", "飘出爱心", "眼冒爱心")
private val actionAliases = listOf(
    faceHoldingTerms,
    floatingHeartTerms,
    listOf("探头", "探出头", "伸出头", "探出脑袋"),
    listOf("挥手", "挥挥手", "挥手打招呼"),
    listOf("竖大拇指", "竖起大拇指", "竖拇指", "比赞"),
    listOf("趴桌", "趴在桌上", "趴在桌子上", "趴桌子"),
    listOf("蜷缩", "蜷成一团", "缩成一团"),
)
private val negativePrefixes = listOf("不", "没", "没有", "不是")
private val wordSeparators = Regex("\\s+")
private const val LOCAL_STICKER_SCORE_WINDOW = 8
private const val LOCAL_STICKER_MOOD_SCORE = 100
private const val SEMANTIC_STICKER_MIN_SIMILARITY = 0.42
private const val SEMANTIC_STICKER_SCORE_WINDOW = 0.05

private fun String.terms() = lowercase().filter { it.isLetterOrDigit() }

private fun String.hasPositiveTerm(term: String): Boolean =
    term in this && negativePrefixes.none { prefix -> prefix + term in this }

private fun String.moods() = emotions.indices.filter { i ->
    emotions[i].any(this::hasPositiveTerm)
}

private fun String.visualAliases(): Set<String> = buildSet {
    for (aliases in actionAliases) {
        if (aliases.any(this@visualAliases::hasPositiveTerm)) addAll(aliases)
    }
    // 单个动作不会自动变成情绪。托脸和冒爱心同时出现才加心动别名。
    if (faceHoldingTerms.any(this@visualAliases::hasPositiveTerm) &&
        floatingHeartTerms.any(this@visualAliases::hasPositiveTerm)
    ) {
        add("心动")
        add("花痴")
    }
}

internal fun stickerDescriptionMatchesQuery(
    description: String,
    query: String,
    emotionTags: List<String> = emptyList(),
): Boolean {
    val text = description.terms()
    val key = query.terms()
    if (key.isEmpty()) return false
    val tags = emotionTags.map { it.terms() }.filter { it.isNotEmpty() }
    val aliases = text.visualAliases() + (text.moods() + tags.flatMap { it.moods() }).flatMap { emotions[it] }
    fun matches(term: String) = text.hasPositiveTerm(term) || term in aliases || tags.any { it.hasPositiveTerm(term) }
    if (matches(key)) return true
    val words = query.trim().split(wordSeparators).map { it.terms() }
    return words.size > 1 && words.all { it.isNotEmpty() && matches(it) }
}

private fun String.negates(term: String): Boolean =
    term.isNotEmpty() && negativePrefixes.any { it + term in this }

private fun String.moodTerms() = emotions.filter { this in it }.flatten().ifEmpty { listOf(this) }

private fun contradicts(key: String, terms: List<String>, text: String, tags: List<String>): Boolean =
    key.negates(text) || tags.any { key.negates(it) } ||
        terms.any { term -> text.negates(term) || tags.any { it.negates(term) } }

internal fun Sticker.contradictsStickerQuery(query: String): Boolean {
    val key = query.terms()
    return key.isEmpty() || contradicts(key, key.moodTerms(), description.terms(), emotionTags.map { it.terms() })
}

internal fun localStickerMatches(query: String, library: List<Sticker>): List<Sticker> {
    val key = query.terms()
    if (key.isEmpty()) return emptyList()
    val moods = key.moods()
    val moodTerms = key.moodTerms()
    val emotionQuery = moodTerms.size > 1 ||
        library.any { it.enabled && it.emotionTags.any { tag -> tag.terms() == key } }
    // 量词与后续形容词拼出的“只小”等片段不能让两张无关图片命中。
    val words = key.removePrefix("一只").removePrefix("一个").removePrefix("一张")
        .windowed(2).distinct().filterNot { it in genericWords }
    val scored = library.asSequence().filter { it.enabled }.map { item ->
        val text = item.description.terms()
        val tags = item.emotionTags.map { it.terms() }.filter { it.isNotEmpty() }
        val score = when {
            emotionQuery && contradicts(key, moodTerms, text, tags) -> 0
            text.isNotEmpty() && key == text -> 10000
            text.negates(key) || key.negates(text) -> 0
            text.isNotEmpty() && (key in text || text in key) -> 1000 + minOf(key.length, text.length)
            else -> {
                val sharedMoods = moods.count { i ->
                    emotions[i].any { term -> text.hasPositiveTerm(term) || tags.any { it.hasPositiveTerm(term) } }
                }
                val visualMatch = text.visualAliases().any(key::hasPositiveTerm)
                val tagMatch = tags.any { key == it || (it.length >= 2 && key.hasPositiveTerm(it)) }
                sharedMoods * LOCAL_STICKER_MOOD_SCORE + (if (visualMatch) 300 else 0) +
                    (if (tagMatch) 500 else 0) + words.count { it in text }
            }
        }
        item to score
    }.filter { it.second > 0 }.toList()
    val best = scored.maxOfOrNull { it.second } ?: return emptyList()
    // Only a whole mood or tag is interchangeable across descriptions. Scenes keep their score window.
    val cutoff = when {
        emotionQuery -> LOCAL_STICKER_MOOD_SCORE
        best >= LOCAL_STICKER_MOOD_SCORE -> best - LOCAL_STICKER_SCORE_WINDOW
        else -> best
    }
    return scored.filter { it.second >= cutoff }.map { it.first }
}

private val stickerVectors = object : LinkedHashMap<String, List<Float>>(128, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Float>>?) = size > 512
}
private val stickerDiskStores = ConcurrentHashMap<String, PerKeyFileCacheStore<String, List<Float>>>()

internal fun stickerVectorStore(baseDir: File): PerKeyFileCacheStore<String, List<Float>> {
    val dir = baseDir.resolve("sticker_embeddings_v1")
    return stickerDiskStores.computeIfAbsent(dir.absolutePath) {
        PerKeyFileCacheStore(
            dir = dir,
            keyCodec = Base64JsonKeyCodec(String.serializer()),
            valueSerializer = ListSerializer(Float.serializer()),
        )
    }
}

internal suspend fun semanticStickerMatches(
    settings: Settings,
    providers: ProviderManager,
    unmatched: Set<String>,
    appScope: CoroutineScope,
    filesDir: File? = null,
    legacyCacheDir: File? = null,
): Map<String, Set<String>> {
    if (unmatched.isEmpty()) return emptyMap()
    return try {
        val target = resolveMcpToolSemanticTarget(settings) ?: return emptyMap()
        val provider = providers.getProviderByType(target.providerSetting)
        val diskStore = filesDir?.let(::stickerVectorStore)
        val legacyStore = legacyCacheDir?.let(::stickerVectorStore)
        rankStickerDescriptions(unmatched, settings.stickers, target.cacheRouteKey(), diskStore = diskStore, legacyDiskStore = legacyStore) {
            // 响应体读取可能阻塞，外层只在剩余时限内等待，不让网络任务拖住聊天收尾。
            val request = appScope.async(Dispatchers.IO) {
                runCatching { McpToolSemanticSearch.embed(provider, target, it) }
            }
            try {
                request.await().getOrThrow()
            } finally {
                request.cancel()
            }
        }
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Log.w("StickerMatching", "Semantic sticker match failed (${error.javaClass.simpleName})")
        emptyMap()
    }
}

internal fun Sticker.semanticEmbeddingText(): String {
    val base = description.take(100)
    val tags = emotionTags.map(String::trim).filter(String::isNotEmpty)
    if (tags.isEmpty()) return base
    return "$base（情绪：${tags.joinToString("、")}）".take(140)
}

internal suspend fun rankStickerDescriptions(
    queries: Set<String>,
    library: List<Sticker>,
    route: String,
    diskStore: PerKeyFileCacheStore<String, List<Float>>? = null,
    legacyDiskStore: PerKeyFileCacheStore<String, List<Float>>? = null,
    embed: suspend (List<String>) -> List<List<Float>>,
): Map<String, Set<String>> {
    // 仅传新标签和启用的描述，跳过含链接的文案。缓存只持有哈希及向量，不保存对话或地址。
    val links = Regex("https?://", RegexOption.IGNORE_CASE)
    val labels = queries.filterNot(links::containsMatchIn).take(3)
    val descriptions = library.filter { it.enabled && !links.containsMatchIn(it.description) }
        .groupBy { it.semanticEmbeddingText() }
    if (labels.isEmpty() || descriptions.isEmpty()) return emptyMap()
    val vectors = mutableMapOf<String, List<Float>>()
    val inputs = (labels + descriptions.keys).distinct().associateWith { (route + it).embeddingHash() }
    val missing = inputs.filter { (text, hash) ->
        val cached = synchronized(stickerVectors) { stickerVectors[hash] }
            ?: (
                diskStore?.loadEntry(hash)?.value?.takeIf { vectorNorm(it) != null }
                    ?: legacyDiskStore?.loadEntry(hash)?.value?.takeIf { vectorNorm(it) != null }?.also {
                        diskStore?.saveEntry(hash, CacheEntry(it))
                    }
                )?.also { loaded ->
                synchronized(stickerVectors) { stickerVectors[hash] = loaded }
            }
        if (cached != null) vectors[text] = cached
        cached == null
    }.keys
    // 同一回复的所有标签共用时限。已完成的批次立即落盘，避免冷启动重启后反复重算。
    withTimeoutOrNull(3_000L) {
        for (batch in missing.chunked(10)) {
            currentCoroutineContext().ensureActive()
            val result = embed(batch)
            require(result.size == batch.size)
            batch.forEachIndexed { i, text ->
                val v = result[i]
                if (vectorNorm(v) != null) {
                    val hash = inputs.getValue(text)
                    vectors[text] = v
                    synchronized(stickerVectors) { stickerVectors[hash] = v }
                    diskStore?.saveEntry(hash, CacheEntry(v))
                }
            }
        }
    }
    return buildMap {
        for (label in labels) {
            val query = vectors[label] ?: continue
            val norm = vectorNorm(query) ?: continue
            val scores = descriptions.keys.mapNotNull { text ->
                val v = vectors[text] ?: return@mapNotNull null
                if (v.size != query.size) {
                    val hash = inputs.getValue(text)
                    synchronized(stickerVectors) { stickerVectors.remove(hash) }
                    diskStore?.remove(hash)
                    return@mapNotNull null
                }
                val similarity = query.indices.sumOf { query[it].toDouble() * v[it] } / (norm * requireNotNull(vectorNorm(v)))
                text to similarity
            }
            val best = scores.maxOfOrNull { it.second } ?: continue
            if (best < SEMANTIC_STICKER_MIN_SIMILARITY) continue
            val cutoff = maxOf(SEMANTIC_STICKER_MIN_SIMILARITY, best - SEMANTIC_STICKER_SCORE_WINDOW)
            val candidates = scores.asSequence().filter { it.second >= cutoff }
                .flatMap { descriptions.getValue(it.first) }
                .mapTo(hashSetOf()) { it.id }
            put(label, candidates)
        }
    }
}
