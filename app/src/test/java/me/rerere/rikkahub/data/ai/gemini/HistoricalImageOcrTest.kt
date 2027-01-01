package me.rerere.rikkahub.data.ai.gemini

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.encodeBase64
import me.rerere.rikkahub.data.ai.transformers.ocrCacheKey
import me.rerere.rikkahub.data.ai.transformers.ocrInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class HistoricalImageOcrTest {
    @Test
    fun historyUsesTheSameThumbnailForVisionAndOcrWithoutChangingCurrentImages() {
        val image = UIMessagePart.Image("file:///absent.jpg")
        val old = UIMessage(role = MessageRole.USER, parts = listOf(image))
        val current = old.copy(id = Uuid.random())
        val projected = listOf(old, current).projectHistoricalImages(
            mapOf(image.url to HistoricalImagePreview(null, "YWJj")),
        )
        val thumbnail = projected.messages.first().parts.single() as UIMessagePart.Image
        assertEquals("data:image/jpeg;base64,YWJj", thumbnail.encodeBase64().getOrThrow().base64)
        assertEquals("YWJj", thumbnail.ocrInput().encodeBase64(false).getOrThrow().base64)
        assertFalse(image.ocrCacheKey() == thumbnail.ocrCacheKey())
        assertEquals(image.url, image.ocrCacheKey())
        assertSame(current, projected.messages.last())
        assertNull(image.historicalThumbnailBase64)
    }

    @Test
    fun invalidGenerationIdsStillUseTheHistoryBudget() {
        for (id in listOf(JsonNull, JsonPrimitive(" "), JsonPrimitive(22))) {
            val image = UIMessagePart.Image(
                "file:///old.jpg", metadata = buildJsonObject { put("openai_image_call_id", id) },
            )
            val generated = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(image))
            val history = listOf(generated, UIMessage.user("继续"))
            val preview = history.projectHistoricalImages(
                mapOf(image.url to HistoricalImagePreview(thumbnailBase64 = "YWJj")),
                preserveImageGenerationCalls = true,
            )
            assertEquals(image.copy(historicalThumbnailBase64 = "YWJj"), preview.messages.first().parts.single())
            assertEquals(1, history.projectHistoricalImages(emptyMap(), preserveImageGenerationCalls = true).omittedImages)
        }
    }

    @Test
    fun responsesCanReplayGeneratedImagesByIdEvenWithoutALocalThumbnail() {
        val image = UIMessagePart.Image(
            "file:///expired.png", metadata = buildJsonObject { put("openai_image_call_id", "ig_1") },
        )
        val generated = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(image))
        val history = listOf(generated, UIMessage.user("继续"))
        val projection = history.projectHistoricalImages(emptyMap(), preserveImageGenerationCalls = true)
        assertSame(generated, projection.messages.first())
        assertEquals(0, projection.thumbnailBytes)
        assertEquals(1, history.projectHistoricalImages(emptyMap()).omittedImages)
    }

    @Test
    fun lockedScreenshotMacrosDoNotChangeThePrefixAcrossRequests() {
        val image = UIMessagePart.Image("file:///screen.png")
        val first = UIMessage(role = MessageRole.USER, parts = listOf(image))
        val key = HistoricalImageSlotKey(first.id, 0, image.url)
        val locked = LockedHistoricalImageOutcome.Ocr("{{lastUserMessage}} {battery_level} {{random::a::b}}")
        fun request(question: String): String {
            val projection = listOf(first, UIMessage.user(question)).projectHistoricalImages(
                emptyMap(), lockedOutcomes = mapOf(key to locked),
            )
            return me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
                .expandMessages(projection.messages, "") { _, _ -> error("OCR is data") }.first().toText()
        }
        assertEquals(request("first"), request("second"))
        assertTrue(request("first").contains("lastUserMessage"))
    }

    private val oldImage = UIMessagePart.Image("file:///history.jpg")
    private val newImage = UIMessagePart.Image("file:///latest.png")

    @Test
    fun compactVisionLimitsLockedHistoryAndPreservesThePrefixThroughTextAndTools() {
        val images = List(6) { UIMessagePart.Image("file:///private/$it.jpg") }
        val history = images.map { UIMessage(role = MessageRole.USER, parts = listOf(it)) }
        val request = history + UIMessage.user("继续")
        val locks = request.historicalImageSlots().associate {
            it.key to LockedHistoricalImageOutcome.Thumbnail("key-${it.position.message}")
        }
        fun thumbnails(bytes: Int) = locks.values.associate {
            it.contentKey to Base64.getEncoder().encodeToString(ByteArray(bytes))
        }
        val full = request.projectHistoricalImages(emptyMap(), lockedOutcomes = locks, lockedThumbnails = thumbnails(63_750))
        val compact = thumbnails(32_000)
        fun project(messages: List<UIMessage>) = messages.projectHistoricalImages(
            previews = images.associate { it.url to HistoricalImagePreview(transcript = "late OCR") },
            lockedOutcomes = locks, lockedThumbnails = compact, compactVisionHistory = true,
        )
        fun sentBytes(result: HistoricalImageProjection) = result.messages.flatMap { it.parts }
            .filterIsInstance<UIMessagePart.Image>().sumOf {
                it.encodeBase64(false).getOrThrow().base64.toByteArray().size
            }
        val first = project(request)
        assertEquals(510_000, sentBytes(full))
        assertEquals(85_336, sentBytes(first))
        assertEquals(sentBytes(first), first.thumbnailBytes)
        assertTrue(first.newlyLocked.isEmpty())
        assertTrue(first.messages.take(4).all { message ->
            val ref = (message.parts.single() as UIMessagePart.Text).text
            ref.contains(message.createdAt.toString()) && !ref.contains("private") && !ref.contains("late OCR")
        })
        val tail = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Tool("call", "lookup", "{}")))
        assertEquals(first.messages, project(request + tail).messages.dropLast(1))
        assertEquals(first.messages, project(request + UIMessage.user("继续")).messages.dropLast(1))
        val next = UIMessage(role = MessageRole.USER, parts = listOf(newImage))
        val current = project(request + next)
        assertSame(next, current.messages.last())
        assertEquals(first.messages, current.messages.dropLast(1))
        val after = (request + next + UIMessage.user("继续")).projectHistoricalImages(
            mapOf(newImage.url to HistoricalImagePreview(null, "QQ==", "new")),
            lockedOutcomes = locks, lockedThumbnails = compact, compactVisionHistory = true,
        )
        assertEquals(listOf(4), first.messages.indices.filter { first.messages[it] != after.messages[it] })
        assertEquals(listOf(images.last().url, newImage.url), after.messages.flatMap { it.parts }
            .filterIsInstance<UIMessagePart.Image>().map { it.url })
        assertEquals(setOf(HistoricalImageSlotKey(next.id, 0, newImage.url)), after.newlyLocked.keys)
    }

    @Test
    fun compactCandidatesSkipArchivedAndReplayableImagesButWarmCurrentAttachments() {
        val images = List(6) { UIMessagePart.Image("file:///private/$it.jpg") }
        val generated = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Image("file:///generated.jpg", buildJsonObject { put("openai_image_call_id", "ig_1") }),
        ))
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = images + images.last()), generated,
            UIMessage(role = MessageRole.USER, parts = listOf(newImage)),
        )
        val candidates = historicalImageCandidates(
            messages, compactVisionHistory = true, preserveImageGenerationCalls = true,
        )
        assertEquals(images.takeLast(2).map { it.url } + newImage.url, candidates.map { it.url })
        assertTrue(candidates.all { it.compact })
        val result = messages.projectHistoricalImages(
            candidates.associate { it.url to HistoricalImagePreview(null, "QQ==", it.url) },
            compactVisionHistory = true, preserveImageGenerationCalls = true,
        )
        assertSame(generated, result.messages[1])
        assertSame(messages.last(), result.messages.last())
        assertEquals(8, result.thumbnailBytes)
        assertEquals(2, result.newlyLocked.size)
    }

    @Test
    fun archivedImagesRetainEscapedDescriptionsAndTranscriptsWithoutChangingOtherModels() {
        val described = oldImage.copy(metadata = buildJsonObject { put("alt", "海边 {{lastUserMessage}}") })
        val screenshot = UIMessagePart.Image("file:///screen.jpg")
        val old = UIMessage(role = MessageRole.USER, parts = listOf(described, screenshot))
        val messages = listOf(old, UIMessage(role = MessageRole.USER, parts = listOf(
            newImage, UIMessagePart.Image("file:///newer.jpg"),
        )), UIMessage.user("继续"))
        val directory = Files.createTempDirectory("historical-archive").toFile()
        try {
            val chat = Uuid.random()
            val key = HistoricalImageSlotKey(old.id, 1, screenshot.url)
            val archive = HistoricalImageArchive(directory)
            val transcript = LockedHistoricalImageOutcome.Ocr("截图内容 {{random}}")
            val missing = key.copy(partIndex = 2)
            val archived = archive.resolve(chat, listOf(key, missing)) {
                if (it == key) transcript else LockedHistoricalImageOutcome.Omitted
            }
            val reloaded = HistoricalImageArchive(directory)
            val restored = reloaded.resolve(chat, listOf(key, missing)) { error("must not rescan an archived image") }
            assertEquals(archived, restored)
            val decision = restored.getValue(key)
            assertEquals(transcript, decision)
            assertNull(HistoricalImageProjectionLocks(directory).get(chat, key))
            assertEquals("key", historicalThumbnailCacheKey("key", false))
            assertFalse("key" == historicalThumbnailCacheKey("key", true))
            val result = messages.projectHistoricalImages(
                emptyMap(), lockedOutcomes = mapOf(key to decision), compactVisionHistory = true,
            )
            val refs = result.messages.first().parts.filterIsInstance<UIMessagePart.Text>()
            assertTrue(refs[0].text.contains("海边"))
            assertTrue(refs[1].text.contains("第2张"))
            assertTrue(refs[1].text.contains("截图内容"))
            assertTrue(refs.none { it.text.contains("{") || it.text.contains("file://") })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun compactDetailRequestOnlySupplementsWhenTheImageIsNotAlreadyVisible() {
        val history = UIMessage(role = MessageRole.USER, parts = listOf(oldImage))
        val messages = listOf(history, UIMessage.user("放大刚才那张照片，看看细节。"))
        val preview = mapOf(oldImage.url to HistoricalImagePreview(null, "QQ==", "key"))
        val visible = messages.projectHistoricalImages(preview, compactVisionHistory = true)
        assertEquals(0, visible.supplementedImages)
        assertEquals(4, visible.thumbnailBytes)
        val locked = mapOf(HistoricalImageSlotKey(history.id, 0, oldImage.url) to LockedHistoricalImageOutcome.Ocr("OCR"))
        val requested = messages.projectHistoricalImages(preview, lockedOutcomes = locked, compactVisionHistory = true)
        assertEquals(1, requested.supplementedImages)
        assertEquals(4, requested.thumbnailBytes)
        val selected = messages.projectHistoricalImages(
            preview, protectReferencedImages = false, lockedOutcomes = locked, compactVisionHistory = true,
        )
        assertEquals(0, selected.supplementedImages)
        assertEquals(requested.messages.first(), selected.messages.first())
    }

    @Test
    fun `next turn locks each slot independently and tool continuation ignores late OCR`() {
        val user = UIMessage(role = MessageRole.USER, parts = listOf(oldImage, oldImage))
        val current = listOf(user).projectHistoricalImages(emptyMap())
        assertSame(user, current.messages.single())
        assertTrue(current.newlyLocked.isEmpty())

        val generated = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(oldImage))
        val history = listOf(user, generated, UIMessage.user("继续"))
        val first = history.projectHistoricalImages(mapOf(oldImage.url to HistoricalImagePreview("original", "AAAA", "key")))
        val locks = first.newlyLocked
        assertEquals(3, locks.size)
        assertEquals(LockedHistoricalImageOutcome.Ocr("original"), locks[HistoricalImageSlotKey(user.id, 1, oldImage.url)])
        assertEquals(LockedHistoricalImageOutcome.Thumbnail("key"), locks[HistoricalImageSlotKey(generated.id, 0, oldImage.url)])
        val tail = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Tool("id", "lookup", "{}")))
        val next = (history + tail).projectHistoricalImages(
            mapOf(oldImage.url to HistoricalImagePreview("later", "BBBB", "changed")),
            lockedOutcomes = locks,
            lockedThumbnails = mapOf("key" to "AAAA"),
        )
        assertEquals(first.messages, next.messages.take(history.size))
        assertEquals(3, next.lockedProjectionHits)
        assertTrue(next.newlyLocked.isEmpty())
        assertSame(tail, next.messages.last())
        val replaced = user.copy(parts = listOf(newImage))
        val edited = listOf(replaced, history.last()).projectHistoricalImages(emptyMap(), lockedOutcomes = locks)
        assertEquals(setOf(HistoricalImageSlotKey(user.id, 0, newImage.url)), edited.newlyLocked.keys)
    }

    @Test
    fun `thumbnail cannot turn into OCR and omitted slots never reclaim released budget`() {
        val first = UIMessage(role = MessageRole.USER, parts = listOf(oldImage))
        val second = UIMessage(role = MessageRole.USER, parts = listOf(newImage))
        val last = UIMessage.user("继续")
        val full = "A".repeat(HISTORICAL_IMAGE_BASE64_BUDGET)
        val previews = mapOf(
            oldImage.url to HistoricalImagePreview(null, full, "old"),
            newImage.url to HistoricalImagePreview(null, "QQ==", "new"),
        )
        val baseline = listOf(first, second, last).projectHistoricalImages(previews)
        val locks = baseline.newlyLocked
        assertEquals(1, baseline.budgetOmittedCount)
        assertEquals(LockedHistoricalImageOutcome.Omitted, locks[HistoricalImageSlotKey(second.id, 0, newImage.url)])
        val late = previews.mapValues { it.value.copy(transcript = "late OCR") }
        val next = listOf(first, second, last).projectHistoricalImages(late, lockedOutcomes = locks)
        assertEquals(baseline.messages, next.messages)
        assertEquals(0, next.budgetOmittedCount)
        val compacted = listOf(second, last).projectHistoricalImages(late, lockedOutcomes = locks)
        assertEquals(baseline.messages.drop(1), compacted.messages)
        assertEquals(0, compacted.thumbnailBytes)
        val bothLocked = locks + (HistoricalImageSlotKey(second.id, 0, newImage.url) to LockedHistoricalImageOutcome.Thumbnail("new"))
        val over = listOf(first, second, last).projectHistoricalImages(late, lockedOutcomes = bothLocked)
        assertEquals(full.length + 4, over.thumbnailBytes)
        assertEquals(0, over.omittedImages)
        assertTrue(over.newlyLocked.isEmpty())
    }

    @Test
    fun `disk locks survive restart are scoped by chat and keep the first decision`() {
        val directory = Files.createTempDirectory("historical-locks").toFile()
        try {
            val chat = Uuid.random()
            val key = HistoricalImageSlotKey(Uuid.random(), 0, oldImage.url)
            val decisions = mapOf(
                key to LockedHistoricalImageOutcome.Ocr("saved"),
                key.copy(partIndex = 1) to LockedHistoricalImageOutcome.Thumbnail("hash"),
                key.copy(partIndex = 2) to LockedHistoricalImageOutcome.Omitted,
            )
            val locks = HistoricalImageProjectionLocks(directory)
            locks.lock(chat, decisions)
            val conflicts = locks.lock(chat, mapOf(key to LockedHistoricalImageOutcome.Omitted))
            assertEquals(mapOf(key to decisions.getValue(key)), conflicts)
            val reloaded = HistoricalImageProjectionLocks(directory)
            decisions.forEach { (slot, outcome) -> assertEquals(outcome, reloaded.get(chat, slot)) }
            assertNull(reloaded.get(Uuid.random(), key))
            val json = directory.resolve("historical_image_projection_locks_v1.json").readText()
            assertFalse(json.contains(chat.toString()))
            assertFalse(json.contains(oldImage.url))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `empty warm failure marker retries before locking the thumbnail`() {
        var saved: String? = null
        val preview = requireNotNull(prepareHistoricalImagePreview(
            key = "key", transcript = null, needsThumbnail = true, cachedThumbnail = "",
            encodeThumbnail = { "YWJj" },
            isCurrent = { true },
            cacheThumbnail = { saved = it },
        ))
        assertEquals("YWJj", saved)
        val user = UIMessage(role = MessageRole.USER, parts = listOf(oldImage))
        val projection = listOf(user, UIMessage.user("继续")).projectHistoricalImages(mapOf(oldImage.url to preview))
        assertEquals(LockedHistoricalImageOutcome.Thumbnail("key"), projection.newlyLocked.values.single())
        assertEquals(oldImage.copy(historicalThumbnailBase64 = "YWJj"), projection.messages.first().parts.single())
    }

    @Test
    fun `a replacement during encoding cannot publish the new file under the old content key`() {
        var version = 1
        val preview = prepareHistoricalImagePreview(
            key = "old", transcript = null, needsThumbnail = true, cachedThumbnail = null,
            encodeThumbnail = { version++; "new bytes" },
            isCurrent = { version == 1 },
            cacheThumbnail = { error("Cannot cache bytes from another version") },
        )
        assertEquals(2, version)
        assertNull(preview)
    }

    @Test
    fun `only cached user history is replaced across tool continuation`() {
        val history = UIMessage(role = MessageRole.USER, parts = listOf(oldImage, UIMessagePart.Text("original caption")))
        val generated = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(oldImage))
        val latest = UIMessage(role = MessageRole.USER, parts = listOf(newImage))
        val toolResult = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Tool("call", "lookup", "{}", output = listOf(UIMessagePart.Text("tool output")))),
        )
        val messages = listOf(history, generated, latest, toolResult)

        val projection = messages.projectHistoricalImages(
            mapOf(oldImage.url to HistoricalImagePreview("OCR", "YWJj"), newImage.url to HistoricalImagePreview("too new")),
        )
        val outgoing = projection.messages

        assertEquals(
            listOf(
                HistoricalImageCandidate(oldImage.url, useOcr = true, needsThumbnail = true),
                HistoricalImageCandidate(newImage.url, useOcr = true, needsThumbnail = false),
            ),
            historicalImageCandidates(messages),
        )
        assertEquals(listOf(UIMessagePart.Text("OCR"), UIMessagePart.Text("original caption")), outgoing.first().parts)
        assertSame(oldImage, history.parts.first())
        assertEquals(oldImage.copy(historicalThumbnailBase64 = "YWJj"), outgoing[1].parts.single())
        assertEquals(4, projection.thumbnailBytes)
        assertSame(latest, outgoing[2])
        assertSame(toolResult, outgoing[3])
    }

    @Test
    fun `ambiguous references do not restore every original historical image`() {
        val photo = UIMessagePart.Image("file:///recent.jpg")
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(oldImage)),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(photo)),
            UIMessage.user("这张图真好看，就是刚才那张照片。"),
        )
        val candidates = historicalImageCandidates(messages)
        val projection = messages.projectHistoricalImages(
            mapOf(
                oldImage.url to HistoricalImagePreview(transcript = "OCR"),
                photo.url to HistoricalImagePreview(thumbnailBase64 = "YWJj"),
            ),
        )

        assertEquals(2, candidates.size)
        assertEquals(listOf(UIMessagePart.Text("OCR")), projection.messages[0].parts)
        assertEquals(photo.copy(historicalThumbnailBase64 = "YWJj"), projection.messages[1].parts.single())
        assertEquals(listOf(UIMessagePart.Text("这张图真好看，就是刚才那张照片。")), projection.messages.last().parts)
        assertEquals(0, projection.supplementedImages)
        assertSame(oldImage, messages.first().parts.single())
    }

    @Test
    fun `heartbeat instructions about screenshots do not protect archived images`() {
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(oldImage)),
            UIMessage.user("心跳遇到截图时应按工具规则处理"),
        )
        val candidates = historicalImageCandidates(messages, protectReferencedImages = false)
        val projection = messages.projectHistoricalImages(
            mapOf(oldImage.url to HistoricalImagePreview("cached text")),
            protectReferencedImages = false,
        )

        assertEquals(listOf(oldImage.url), candidates.map { it.url })
        assertEquals(listOf(UIMessagePart.Text("cached text")), projection.messages.first().parts)
        assertSame(messages.last(), projection.messages.last())
    }

    @Test
    fun `missing previews use placeholders and preserve thought signatures`() {
        val signed = oldImage.copy(metadata = buildJsonObject { put("thoughtSignature", "signed") })
        val remote = UIMessagePart.Image("https://example.local/picture.jpg")
        val history = UIMessage(role = MessageRole.USER, parts = listOf(oldImage, signed, remote))
        val messages = listOf(history, UIMessage.user("继续"))

        val outgoing = messages.projectHistoricalImages(mapOf(oldImage.url to HistoricalImagePreview("")))

        assertEquals(listOf(oldImage.url), historicalImageCandidates(messages).map { it.url })
        assertEquals(3, outgoing.omittedImages)
        assertEquals(0, outgoing.thumbnailBytes)
        assertTrue(outgoing.messages.first().parts.all { it is UIMessagePart.Text })
        assertEquals(signed.metadata, outgoing.messages.first().parts[1].metadata)
        assertSame(remote, history.parts.last())
    }

    @Test
    fun `byte budget keeps the oldest thumbnails and permits exact fit`() {
        val images = List(9) { index -> UIMessagePart.Image("file:///history-${index}.jpg") }
        val messages = images.map { UIMessage(role = MessageRole.ASSISTANT, parts = listOf(it)) } +
            UIMessage(role = MessageRole.USER, parts = listOf(newImage))
        val previews = images.associate { it.url to HistoricalImagePreview(thumbnailBase64 = "A".repeat(100_000)) }

        val projection = messages.projectHistoricalImages(previews)

        assertEquals(800_000, projection.thumbnailBytes)
        assertEquals(1, projection.omittedImages)
        assertTrue(projection.messages.subList(0, 8).all { it.parts.single() is UIMessagePart.Image })
        assertTrue(projection.messages[8].parts.single() is UIMessagePart.Text)
        assertSame(newImage, projection.messages.last().parts.single())
    }

    @Test
    fun `later no-OCR images and OCR completion never displace the old prefix thumbnail`() {
        val oldImages = List(2) { index -> UIMessagePart.Image("file:///old-$index.png") }
        val newImages = List(3) { index -> UIMessagePart.Image("file:///new-$index.png") }
        val oldPreviews = oldImages.associate { image ->
            image.url to HistoricalImagePreview(thumbnailBase64 = "O".repeat(HISTORICAL_IMAGE_BASE64_BUDGET / 2))
        }
        val newPreviews = newImages.associate { image ->
            image.url to HistoricalImagePreview(thumbnailBase64 = "N".repeat(200_000))
        }
        val prefix = listOf(
            UIMessage(role = MessageRole.USER, parts = oldImages),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("旧回复"))),
            UIMessage.user("继续"),
        )
        val baseline = prefix.projectHistoricalImages(oldPreviews)
        val firstAddedImage = prefix + listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("新回合"))),
            UIMessage(role = MessageRole.USER, parts = listOf(newImages[0])),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("新回复"))),
            UIMessage.user("继续"),
        )
        val firstAddedProjection = firstAddedImage.projectHistoricalImages(
            oldPreviews + (newImages[0].url to newPreviews.getValue(newImages[0].url)),
        )
        val secondAddedImage = firstAddedImage + listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("新回合"))),
            UIMessage(role = MessageRole.USER, parts = listOf(newImages[1])),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("新回复"))),
            UIMessage.user("继续"),
        )
        val secondAddedProjection = secondAddedImage.projectHistoricalImages(
            oldPreviews + newPreviews.filterKeys {
                it != newImages[2].url
            },
        )
        val thirdAddedImage = secondAddedImage + listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("新回合"))),
            UIMessage(role = MessageRole.USER, parts = listOf(newImages[2])),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("新回复"))),
            UIMessage.user("继续"),
        )
        val thirdAddedProjection = thirdAddedImage.projectHistoricalImages(
            oldPreviews + newPreviews,
        )
        val afterOcrCompletes = thirdAddedImage.projectHistoricalImages(
            oldPreviews + newPreviews + (newImages[2].url to HistoricalImagePreview(transcript = "新图 OCR 完成")),
        )

        assertEquals(baseline.messages, firstAddedProjection.messages.take(prefix.size))
        assertEquals(baseline.messages, secondAddedProjection.messages.take(prefix.size))
        assertEquals(baseline.messages, thirdAddedProjection.messages.take(prefix.size))
        assertEquals(baseline.messages, afterOcrCompletes.messages.take(prefix.size))
        assertTrue(thirdAddedProjection.messages[12].parts.single() is UIMessagePart.Text)
        assertEquals(listOf(UIMessagePart.Text("新图 OCR 完成")), afterOcrCompletes.messages[12].parts)
    }

    @Test
    fun `current boundary images are warmed without changing the current request projection`() {
        val currentImage = UIMessagePart.Image("file:///boundary.png")
        val generatedImage = UIMessagePart.Image("file:///generated.png")
        val generatedTool = UIMessagePart.Tool(
            toolCallId = "image-call",
            toolName = "generate_image",
            input = "{}",
            output = listOf(generatedImage),
        )
        val messages = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(generatedTool)),
            UIMessage(role = MessageRole.USER, parts = listOf(currentImage)),
        )

        assertEquals(
            listOf(
                HistoricalImageCandidate(currentImage.url, useOcr = true, needsThumbnail = false),
            ),
            historicalImageCandidates(messages),
        )
        val projection = messages.projectHistoricalImages(emptyMap())
        assertSame(messages.last(), projection.messages.last())
        assertSame(generatedTool, projection.messages.first().parts.single())
        assertEquals(0, projection.omittedImages)

        val repeatedImage = UIMessagePart.Image("file:///same.png")
        assertEquals(
            listOf(HistoricalImageCandidate(repeatedImage.url, useOcr = true, needsThumbnail = true)),
            historicalImageCandidates(
                listOf(
                    UIMessage(role = MessageRole.ASSISTANT, parts = listOf(repeatedImage)),
                    UIMessage(role = MessageRole.USER, parts = listOf(repeatedImage)),
                ),
            ),
        )
    }

    @Test
    fun `candidate limit keeps the newest historical images`() {
        val images = List(33) { index -> UIMessagePart.Image("file:///history-$index.jpg") }
        val messages = images.map { UIMessage(role = MessageRole.ASSISTANT, parts = listOf(it)) } +
            UIMessage.user("放大刚才那张照片，看看细节。")

        val candidates = historicalImageCandidates(messages)

        val required = images.mapTo(mutableSetOf()) { it.url }
        assertEquals(33, historicalImageCandidates(messages, requiredUrls = required).size)
        assertEquals(32, candidates.size)
        assertFalse(candidates.any { it.url == images.first().url })
        assertTrue(candidates.any { it.url == images.last().url })
        assertEquals(images.last().url, messages.historicalImageSupplementUrl())
    }

    @Test
    fun `warm queue retains new candidates and merges repeated URLs while busy`() {
        val queue = HistoricalImageWarmQueue()
        val active = HistoricalImageCandidate("file:///active.png", useOcr = false, needsThumbnail = true)
        val waiting = HistoricalImageCandidate("file:///waiting.png", useOcr = false, needsThumbnail = true)
        val boundary = HistoricalImageCandidate("file:///boundary.png", useOcr = true, needsThumbnail = false)
        val generated = HistoricalImageCandidate("file:///generated.png", useOcr = false, needsThumbnail = true)

        queue.enqueue(listOf(waiting, active))
        assertEquals(active, queue.takeNext())
        queue.enqueue(listOf(waiting.copy(useOcr = true, needsThumbnail = false), generated, boundary))

        assertEquals(boundary, queue.takeNext())
        assertEquals(generated, queue.takeNext())
        assertEquals(waiting.copy(useOcr = true), queue.takeNext())
        assertTrue(queue.isEmpty())
    }

    @Test
    fun `warm coordinator waits briefly and drains candidates added while its worker is busy`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val first = HistoricalImageCandidate("file:///first.png", useOcr = false, needsThumbnail = true)
        val second = HistoricalImageCandidate("file:///second.png", useOcr = false, needsThumbnail = true)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val activeWorkers = AtomicInteger()
        val maxActiveWorkers = AtomicInteger()
        val processed = mutableListOf<String>()
        val coordinator = HistoricalImageWarmCoordinator(
            scope = scope,
            dispatcher = Dispatchers.Unconfined,
            queue = HistoricalImageWarmQueue(),
            process = { candidate ->
                val active = activeWorkers.incrementAndGet()
                maxActiveWorkers.updateAndGet { maxOf(it, active) }
                try {
                    if (candidate.url == first.url) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    processed += candidate.url
                } finally {
                    activeWorkers.decrementAndGet()
                }
            },
        )

        try {
            coordinator.enqueue(listOf(first))
            firstStarted.await()
            coordinator.enqueue(listOf(second))

            assertFalse(coordinator.awaitRecentCache(timeoutMs = 25L))
            releaseFirst.complete(Unit)

            assertTrue(coordinator.awaitRecentCache(timeoutMs = 1_000L))
            assertEquals(listOf(first.url, second.url), processed)
            assertEquals(1, maxActiveWorkers.get())
        } finally {
            releaseFirst.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `warm coordinator restarts when a candidate arrives after the empty check`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val first = HistoricalImageCandidate("file:///drained.png", useOcr = false, needsThumbnail = true)
        val queuedAtCompletion = HistoricalImageCandidate("file:///completion-race.png", useOcr = false, needsThumbnail = true)
        val queueObservedEmpty = CompletableDeferred<Unit>()
        val allowWorkerCompletion = CompletableDeferred<Unit>()
        val emptyChecks = AtomicInteger()
        val processed = mutableListOf<String>()
        val coordinator = HistoricalImageWarmCoordinator(
            scope = scope,
            dispatcher = Dispatchers.Unconfined,
            queue = HistoricalImageWarmQueue(),
            process = { processed += it.url },
            onQueueObservedEmpty = {
                if (emptyChecks.incrementAndGet() == 1) {
                    queueObservedEmpty.complete(Unit)
                    allowWorkerCompletion.await()
                }
            },
        )

        try {
            coordinator.enqueue(listOf(first))
            queueObservedEmpty.await()
            coordinator.enqueue(listOf(queuedAtCompletion))
            assertEquals(1, emptyChecks.get())

            allowWorkerCompletion.complete(Unit)

            assertTrue(coordinator.awaitRecentCache(timeoutMs = 1_000L))
            assertEquals(listOf(first.url, queuedAtCompletion.url), processed)
            assertEquals(2, emptyChecks.get())
        } finally {
            allowWorkerCompletion.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun `high detail reference appends one bounded recent image to the current request`() {
        val photo = UIMessagePart.Image("file:///recent.jpg")
        val history = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(oldImage)),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(photo)),
            UIMessage.user("放大刚才那张照片，看看细节。"),
        )
        val preview = HistoricalImagePreview(thumbnailBase64 = "YWJj")
        val projection = history.projectHistoricalImages(mapOf(oldImage.url to preview, photo.url to preview))

        assertEquals(photo.url, history.historicalImageSupplementUrl())
        assertTrue(historicalImageCandidates(history).first { it.url == photo.url }.needsThumbnail)
        assertEquals(12, projection.thumbnailBytes)
        assertEquals(photo.copy(historicalThumbnailBase64 = "YWJj"), projection.messages[1].parts.single())
        assertEquals(
            listOf(UIMessagePart.Text("放大刚才那张照片，看看细节。"), photo.copy(historicalThumbnailBase64 = "YWJj")),
            projection.messages.last().parts,
        )
        assertEquals(1, projection.supplementedImages)
    }

    @Test
    fun `supplement is appended to the latest user request before tool continuation`() {
        val photo = UIMessagePart.Image("file:///recent-photo.jpg")
        val request = UIMessage.user("放大刚才那张照片，看看细节。")
        val toolContinuation = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Tool("call", "lookup", "{}", output = listOf(UIMessagePart.Text("tool output")))),
        )
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(oldImage)),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(photo)),
            request,
            toolContinuation,
        )
        val preview = HistoricalImagePreview(thumbnailBase64 = "YWJj")

        val projection = messages.projectHistoricalImages(
            mapOf(oldImage.url to preview, photo.url to preview),
        )

        assertEquals(
            listOf(UIMessagePart.Text("放大刚才那张照片，看看细节。"), photo.copy(historicalThumbnailBase64 = "YWJj")),
            projection.messages[2].parts,
        )
        assertSame(toolContinuation, projection.messages[3])
        assertEquals(1, projection.supplementedImages)
    }

    @Test
    fun `supplemented historical images stay within the shared thumbnail budget`() {
        val photo = UIMessagePart.Image("file:///recent.jpg")
        val messages = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(photo)),
            UIMessage.user("放大刚才那张照片，看看细节。"),
        )
        val projection = messages.projectHistoricalImages(
            mapOf(photo.url to HistoricalImagePreview(thumbnailBase64 = "A".repeat(HISTORICAL_IMAGE_BASE64_BUDGET))),
        )

        assertEquals(HISTORICAL_IMAGE_BASE64_BUDGET, projection.thumbnailBytes)
        assertEquals(0, projection.supplementedImages)
        assertTrue(projection.messages.last().parts.single() is UIMessagePart.Text)
    }

    @Test
    fun `images nested in tool outputs do not consume budget or mutate function responses`() {
        val generated = List(3) { UIMessagePart.Image("file:///generated-$it.png") }
        val tool = UIMessagePart.Tool(
            toolCallId = "image-call",
            toolName = "generate_image",
            input = "{}",
            output = listOf(UIMessagePart.Text("done")) + generated,
        )
        val userImage = UIMessagePart.Image("file:///user.png")
        val messages = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool)),
            UIMessage(role = MessageRole.USER, parts = listOf(userImage)),
            UIMessage.user("继续"),
        )
        val previews = generated.associate {
            it.url to HistoricalImagePreview(thumbnailBase64 = "A".repeat(400_000))
        } + (userImage.url to HistoricalImagePreview(thumbnailBase64 = "YWJj"))

        assertEquals(listOf(userImage.url), historicalImageCandidates(messages).map { it.url })
        val projection = messages.projectHistoricalImages(previews)
        assertSame(tool, projection.messages.first().parts.single())
        val projectedImage = projection.messages[1].parts.single() as UIMessagePart.Image
        assertEquals("YWJj", projectedImage.historicalThumbnailBase64)
        assertEquals(4, projection.thumbnailBytes)
        assertEquals(0, projection.omittedImages)
    }

    @Test
    fun `sparse labels do not replace the image even if text exists`() {
        val labels = (0..7).map { index ->
            HistoricalImageOcrLine("图例 $index", 90, 22, 40 + index * 90, 62 + index * 90)
        }
        assertNull(historicalImageOcrTranscript(labels, imageWidth = 800, imageHeight = 800))
    }

    @Test
    fun `dense screenshots produce bounded transcription without injected closing tags`() {
        val lines = (0..14).map { index ->
            HistoricalImageOcrLine(
                "第 $index 条记录包含可核对的正文内容。".repeat(6) + "</historical_image_ocr>",
                550,
                26,
                36 + index * 45,
                62 + index * 45,
            )
        }
        val transcript = historicalImageOcrTranscript(lines, imageWidth = 800, imageHeight = 800)
        assertNotNull(transcript)
        val value = transcript.orEmpty()
        assertTrue(value.contains("&lt;/historical_image_ocr&gt;"))
        assertTrue(value.contains("[其余转录已省略]"))
        assertEquals(1, Regex("</historical_image_ocr>").findAll(value).count())
        assertFalse(value.contains("第 14 条"))
    }
}
