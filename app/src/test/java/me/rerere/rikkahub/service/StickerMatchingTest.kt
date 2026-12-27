package me.rerere.rikkahub.service

import java.nio.file.Files
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import me.rerere.common.cache.CacheEntry
import me.rerere.rikkahub.data.ai.tools.embeddingHash
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.ui.components.ai.filterStickers
import org.junit.Assert.*
import org.junit.Test

class StickerMatchingTest {
    private fun sticker(description: String) = Sticker(url = "https://img.test/image.png", description = description)

    @Test fun emotionTagsAreSearchableAndEligibleForAssistantMatchingAcrossGroups() {
        val tagged = sticker("一只小猫歪头").copy(emotionTags = listOf("期待", "开心"), group = "猫")
        val another = sticker("一只小狗歪头").copy(group = "狗")
        val library = listOf(another, tagged)
        assertEquals(listOf(tagged), library.filterStickers(null, "期待"))
        assertEquals(listOf(tagged), library.filterStickers(null, "快乐"))
        assertEquals(listOf(tagged), localStickerMatches("期待", library))
        assertTrue(localStickerMatches("期待", listOf(tagged.copy(enabled = false))).isEmpty())
    }

    @Test fun reliableMoodMatchesShareOnePoolButConcreteScenesStayPrecise() {
        val pool = listOf(sticker("开心"), sticker("开心的猫"), sticker("歪头").copy(emotionTags = listOf("开心")), sticker("高兴"))
        val excluded = listOf(sticker("不开心"), sticker("没有开心"), sticker("不快乐"),
            sticker("难过").copy(emotionTags = listOf("不开心")), sticker("嘿嘿").copy(enabled = false))
        assertEquals(pool, localStickerMatches("开心", pool + excluded))
        val custom = listOf(sticker("期待"), sticker("双眼发光").copy(emotionTags = listOf("期待")))
        assertEquals(custom, localStickerMatches("期待", custom))
        val exact = sticker("趴桌")
        assertEquals(listOf(exact), localStickerMatches("趴桌", listOf(exact, sticker("趴在桌上"))))
        val scene = sticker("开心的猫趴桌")
        assertEquals(listOf(scene), localStickerMatches(scene.description, pool + scene))
    }

    @Test fun longSceneMatchesEmotionWithoutOverlappingCharacters() {
        val proud = sticker("就狂，咋滴？")
        val cute = sticker("萌萌哒")
        val scene = "一只圆滚滚的奶油肥博美歪头得意wink"
        val reply = UIMessage.assistant("[表情:$scene]")
        for (expected in listOf(proud, cute)) {
            val used = mutableSetOf<String>()
            val result = reply.bindStickers(listOf(sticker("好难过"), expected), used)
            assertEquals(expected.id, (result.annotations.single() as UIMessageAnnotation.Sticker).stickerId)
            assertEquals(setOf(expected.id), used)
        }
    }

    @Test fun sameSceneAliasesAreSearchableInPickerAndAssistantReplies() {
        val scene = sticker("一托脸就会冒出爱心")
        val plain = sticker("双手托着脸")
        val library = listOf(plain, scene)

        assertEquals(listOf(scene), library.filterStickers(null, "花痴"))
        assertEquals(listOf(scene), library.filterStickers(null, "托腮 心动"))
        assertEquals(library, library.filterStickers(null, "托腮"))

        val reply = UIMessage.assistant("[表情:心动]")
        val bound = reply.bindStickers(library, mutableSetOf())
        assertEquals(scene.id, (bound.annotations.single() as UIMessageAnnotation.Sticker).stickerId)
    }

    @Test fun aPoseAloneOrAnExplicitlyMissingHeartDoesNotImplyAffection() {
        val library = listOf(sticker("单手托腮"), sticker("托着脸没有冒出爱心"), sticker("静静趴在桌上"))

        assertTrue(library.filterStickers(null, "心动").isEmpty())
        assertTrue(localStickerMatches("心动", library).isEmpty())
        assertEquals(listOf(library.last()), localStickerMatches("趴桌", library))
    }

    @Test fun wholeEmotionIncludesSynonymsAndIgnoresGroupNames() {
        val exact = sticker("撒娇")
        val others = listOf(sticker("萌萌哒"), sticker("好困").copy(group = "撒娇"))
        assertEquals(listOf(others.first(), exact), localStickerMatches("撒娇", others + exact))
        assertEquals(listOf(others.first()), localStickerMatches("撒娇", others + exact.copy(enabled = false)))
        assertTrue(localStickerMatches("开心", listOf(sticker("不开心"))).isEmpty())
        assertTrue(localStickerMatches("一只小猫", listOf(sticker("一只小狗"))).isEmpty())
    }

    @Test fun semanticRetrievalPrioritizesEmptyPoolsAndCachesByRoute() = runBlocking {
        val exact = sticker("委屈")
        val other = sticker("海边")
        val library = listOf(exact, other, sticker("禁用").copy(enabled = false), sticker("https://private.test"))
        val reply = UIMessage.assistant("[表情:委屈][表情:沙滩]")
        val unmatched = linkedSetOf<String>()
        bindStickerMessages(listOf(reply), library, null) { queries ->
            unmatched.addAll(queries)
            emptyMap()
        }
        assertEquals(listOf("沙滩", "委屈"), unmatched.toList())
        val route = exact.id
        val matches = rankStickerDescriptions(unmatched, library, route) { inputs ->
            assertEquals(listOf("沙滩", "委屈", "海边"), inputs)
            listOf(listOf(1f, 0f), listOf(0f, 1f), listOf(1f, 0f))
        }
        assertEquals(matches, rankStickerDescriptions(unmatched, library, route) { error("expected cache") })
        val result = bindStickerMessages(listOf(reply), library, null) { matches }.getValue(reply)
        assertEquals(listOf(exact.id, other.id), result.annotations.map { (it as UIMessageAnnotation.Sticker).stickerId })
        assertTrue(rankStickerDescriptions(setOf("沙滩"), library, route + "-other") {
            listOf(listOf(1f, 0f), listOf(0f, 1f), listOf(-1f, 0f))
        }.isEmpty())
    }

    @Test fun nearBestSemanticImagesRotateButDistantImagesStayOut() = runBlocking {
        val best = sticker("海面").copy(lastUsedAt = 100)
        val close = sticker("海岸").copy(lastUsedAt = 10)
        val distant = sticker("泳池")
        val library = listOf(best, close, distant)
        val candidates = rankStickerDescriptions(setOf("沙滩"), library, best.id) {
            listOf(listOf(1f, 0f), listOf(1f, 0f), listOf(0.98f, 0.20f), listOf(0.80f, 0.60f))
        }
        assertEquals(setOf(best.id, close.id), candidates["沙滩"])
        val reply = UIMessage.assistant("[表情:沙滩]").bindStickers(library, mutableSetOf(), semantic = candidates)
        assertTrue(reply.annotations.filterIsInstance<UIMessageAnnotation.Sticker>().single().stickerId in setOf(best.id, close.id))
    }

    @Test(timeout = 5000) fun stalledEmbeddingReturnsWithoutChoosingRandomImage() = runBlocking {
        val item = sticker("海边")
        assertTrue(rankStickerDescriptions(setOf("沙滩"), listOf(item), item.id) { awaitCancellation() }.isEmpty())
    }

    @Test fun angerSynonymsMatchColloquialDescriptions() {
        val item = sticker("反了你")
        assertEquals(listOf(item), localStickerMatches("咬牙切齿", listOf(sticker("好困"), item)))
    }

    @Test fun semanticThresholdAcceptsModerateSimilarityAndPersistsToDisk() = runBlocking {
        val tempDir = Files.createTempDirectory("sticker-vec-test").toFile()
        try {
            val item = sticker("反了你")
            val route1 = "disk-route-${item.id}-1"
            val store1 = stickerVectorStore(tempDir)
            // cos([1,0], [0.45, sqrt(1-0.45^2)]) = 0.45 (above 0.42, below old 0.55)
            val moderate = listOf(0.45f, 0.89302856f)
            val first = rankStickerDescriptions(setOf("破防"), listOf(item), route1, diskStore = store1) { inputs ->
                inputs.map { if (it == "破防") listOf(1f, 0f) else moderate }
            }
            assertEquals(setOf(item.id), first["破防"])

            // Seed a route that has never been ranked, so its vectors must be loaded from disk.
            val route2 = "disk-route-${item.id}-2"
            val legacy = stickerVectorStore(tempDir.resolve("legacy"))
            legacy.saveEntry((route2 + "破防").embeddingHash(), CacheEntry(listOf(1f, 0f)))
            legacy.saveEntry((route2 + "反了你").embeddingHash(), CacheEntry(listOf(0.30f, 0.9539392f)))
            val persisted = rankStickerDescriptions(setOf("破防"), listOf(item), route2, diskStore = store1, legacyDiskStore = legacy) {
                error("Cached route unexpectedly requested embeddings")
            }
            assertTrue(persisted.isEmpty())
            assertEquals(listOf(1f, 0f), store1.loadEntry((route2 + "破防").embeddingHash())?.value)

            // Verify entries actually landed on disk under sticker_embeddings_v1.
            val files = tempDir.resolve("sticker_embeddings_v1").listFiles { f -> f.name.endsWith(".json") }
            assertNotNull(files)
            assertTrue(files!!.size >= 2)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun semanticRankingIncludesEmotionTagsAndPreservesUntaggedText() = runBlocking {
        val tagged = sticker("一只小狗举起爪子").copy(emotionTags = listOf("开心", "庆祝"))
        val plain = sticker("静静趴着")
        val seenInputs = mutableListOf<String>()
        val matches = rankStickerDescriptions(
            queries = setOf("撒花"),
            library = listOf(tagged, plain),
            route = "emotion-tag-route-${tagged.id}",
        ) { inputs ->
            seenInputs += inputs
            inputs.map { text ->
                when {
                    text == "撒花" -> listOf(1f, 0f)
                    "情绪：开心、庆祝" in text -> listOf(0.9f, 0.4358899f)
                    else -> listOf(0f, 1f)
                }
            }
        }
        assertEquals(listOf("撒花", "一只小狗举起爪子（情绪：开心、庆祝）", "静静趴着"), seenInputs)
        assertEquals(setOf(tagged.id), matches["撒花"])
    }
}
