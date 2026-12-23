package me.rerere.rikkahub.service

import java.nio.file.Files
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import me.rerere.common.cache.CacheEntry
import me.rerere.rikkahub.data.ai.tools.embeddingHash
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.model.Sticker
import org.junit.Assert.*
import org.junit.Test

class StickerMatchingTest {
    private fun sticker(description: String) = Sticker(url = "https://img.test/image.png", description = description)

    @Test fun longSceneMatchesEmotionWithoutOverlappingCharacters() {
        val proud = sticker("就狂，咋滴？")
        val cute = sticker("萌萌哒")
        val scene = "一只圆滚滚的奶油肥博美歪头得意wink"
        val reply = UIMessage.assistant("[表情:$scene]")
        for (expected in listOf(proud, cute)) {
            val used = mutableSetOf<String>()
            val unmatched = mutableSetOf<String>()
            val result = reply.bindStickers(listOf(sticker("好难过"), expected), used, unmatched = unmatched)
            assertEquals(expected.id, (result.annotations.single() as UIMessageAnnotation.Sticker).stickerId)
            assertTrue(unmatched.isEmpty())
            assertEquals(setOf(expected.id), used)
        }
    }

    @Test fun exactMatchWinsAndGroupsAreIgnored() {
        val exact = sticker("撒娇")
        val others = listOf(sticker("萌萌哒"), sticker("好困").copy(group = "撒娇"))
        assertEquals(listOf(exact), localStickerMatches("撒娇", others + exact))
        assertEquals(listOf(others.first()), localStickerMatches("撒娇", others + exact.copy(enabled = false)))
        assertTrue(localStickerMatches("开心", listOf(sticker("不开心"))).isEmpty())
        assertTrue(localStickerMatches("一只小猫", listOf(sticker("一只小狗"))).isEmpty())
    }

    @Test fun semanticFallbackOnlyFillsNewUnmatchedTagsAndCachesByRoute() = runBlocking {
        val exact = sticker("委屈")
        val other = sticker("海边")
        val library = listOf(exact, other, sticker("禁用").copy(enabled = false), sticker("https://private.test"))
        val reply = UIMessage.assistant("[表情:委屈][表情:沙滩]")
        val unmatched = mutableSetOf<String>()
        val used = mutableSetOf<String>()
        val local = reply.bindStickers(library, used, unmatched = unmatched)
        assertEquals(setOf("沙滩"), unmatched)
        val route = exact.id
        val matches = rankStickerDescriptions(unmatched, library, route) { inputs ->
            assertEquals(listOf("沙滩", "委屈", "海边"), inputs)
            listOf(listOf(1f, 0f), listOf(0f, 1f), listOf(1f, 0f))
        }
        assertEquals(matches, rankStickerDescriptions(unmatched, library, route) { error("expected cache") })
        val result = local.bindStickers(library, used, semantic = matches)
        assertEquals(listOf(exact.id, other.id), result.annotations.map { (it as UIMessageAnnotation.Sticker).stickerId })
        assertTrue(rankStickerDescriptions(unmatched, library, route + "-other") {
            listOf(listOf(1f, 0f), listOf(0f, 1f), listOf(-1f, 0f))
        }.isEmpty())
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
}
