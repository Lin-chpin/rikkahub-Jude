package me.rerere.rikkahub.data.ai.gemini

import android.content.Context
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.net.toUri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.encodeHistoricalImageThumbnail
import me.rerere.common.cache.Base64JsonKeyCodec
import me.rerere.common.cache.LruCache
import me.rerere.common.cache.PerKeyFileCacheStore
import me.rerere.common.cache.SingleFileCacheStore
import me.rerere.rikkahub.AppScope
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.uuid.Uuid

private fun projectionKey(conversationId: Uuid, slot: HistoricalImageSlotKey): String {
    val identity = "$conversationId:${slot.messageId}:${slot.partIndex}:${slot.url}"
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).toHexString()
}

internal class HistoricalImageProjectionLocks(directory: File) {
    private val decisions = LruCache(
        capacity = 512,
        store = SingleFileCacheStore(
            file = directory.resolve("historical_image_projection_locks_v1.json"),
            keySerializer = String.serializer(),
            valueSerializer = LockedHistoricalImageOutcome.serializer(),
        ),
        deleteOnEvict = true,
        preloadFromStore = true,
    )

    fun get(conversationId: Uuid, slot: HistoricalImageSlotKey) = decisions.get(projectionKey(conversationId, slot))

    // Two in-flight requests can have read the same miss before either projects its history.
    @Synchronized
    fun lock(
        conversationId: Uuid,
        newlyLocked: Map<HistoricalImageSlotKey, LockedHistoricalImageOutcome>,
    ): Map<HistoricalImageSlotKey, LockedHistoricalImageOutcome> = buildMap {
        for ((slot, decision) in newlyLocked) {
            val key = projectionKey(conversationId, slot)
            val existing = decisions.get(key)
            if (existing == null) decisions.put(key, decision)
            else if (existing != decision) put(slot, existing)
        }
    }
}

// Archive misses are stable across restarts, but must never omit the image for a different
// model or branch. Batch snapshots so a long imported history writes only once.
internal class HistoricalImageArchive(directory: File) {
    private val snapshots = LruCache(
        capacity = 1,
        store = SingleFileCacheStore(
            file = directory.resolve("historical_image_archive_locks_v1.json"),
            keySerializer = String.serializer(),
            valueSerializer = MapSerializer(String.serializer(), LockedHistoricalImageOutcome.serializer()),
        ),
    )

    @Synchronized
    fun resolve(
        conversationId: Uuid,
        slots: List<HistoricalImageSlotKey>,
        initial: (HistoricalImageSlotKey) -> LockedHistoricalImageOutcome,
    ): Map<HistoricalImageSlotKey, LockedHistoricalImageOutcome> {
        val saved = snapshots.get("slots").orEmpty()
        val updated = saved.toMutableMap()
        val result = slots.associateWith { slot ->
            val key = projectionKey(conversationId, slot)
            val value = updated.remove(key) ?: initial(slot)
            updated[key] = value
            value
        }
        while (updated.size > 512) updated.remove(updated.keys.first())
        if (updated != saved) snapshots.put("slots", updated)
        return result
    }
}

internal fun prepareHistoricalImagePreview(
    key: String,
    transcript: String?,
    needsThumbnail: Boolean,
    cachedThumbnail: String?,
    encodeThumbnail: () -> String?,
    isCurrent: () -> Boolean,
    cacheThumbnail: (String) -> Unit,
): HistoricalImagePreview? {
    // The warm worker uses an empty string to throttle failures. Retry before making a lasting decision.
    val cached = cachedThumbnail?.takeIf { it.isNotEmpty() }
    val thumbnail = cached ?: if (needsThumbnail) encodeThumbnail()?.takeIf { it.isNotEmpty() } else null
    if (!isCurrent()) return null
    if (cached == null && thumbnail != null) cacheThumbnail(thumbnail)
    return HistoricalImagePreview(transcript, thumbnail, key)
}

internal fun historicalThumbnailCacheKey(key: String, compact: Boolean) = if (compact) "compact_v1:$key" else key

internal object HistoricalImageOcr : KoinComponent {
    private const val TAG = "HistoricalImageOcr"
    private const val MIN_IMAGE_BYTES = 32L * 1024
    private const val MAX_IMAGE_BYTES = 24L * 1024 * 1024
    private const val MAX_BITMAP_EDGE = 2_048
    private const val OCR_CACHE_CAPACITY = 256
    private const val PREVIEW_CACHE_CAPACITY = 96
    private const val RESULT_CACHE_MS = 3L * 24 * 60 * 60 * 1_000
    private const val FAILURE_CACHE_MS = 5L * 60 * 1_000
    private const val MAX_WARM_CACHE_WAIT_MS = 1_500L
    private val warmCoordinatorLock = Any()
    private var warmCoordinatorInstance: HistoricalImageWarmCoordinator? = null
    private val ocrExtensions = setOf("png", "jpg", "jpeg")
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

    @Serializable
    private data class CachedOcr(val transcript: String, val expiresAt: Long)

    private data class FileVersion(
        val device: Long,
        val inode: Long,
        val size: Long,
        val modified: Long,
        val modifiedNanos: Long,
        val changed: Long,
        val changedNanos: Long,
    ) {
        val cacheKey: String get() = "$device:$inode:$size:$modified:$modifiedNanos:$changed:$changedNanos"
    }

    private data class Attachment(val file: File, val version: FileVersion)
    private data class ValidatedImage(val version: FileVersion, val key: String)

    private val validated = Collections.synchronizedMap(
        object : LinkedHashMap<String, ValidatedImage>(PREVIEW_CACHE_CAPACITY, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ValidatedImage>?): Boolean =
                size > PREVIEW_CACHE_CAPACITY
        },
    )
    private var caches: ImageCaches? = null

    @Synchronized
    private fun caches(context: Context): ImageCaches =
        caches ?: ImageCaches(context.cacheDir).also { caches = it }

    private class ImageCaches(directory: File) {
        val locks = HistoricalImageProjectionLocks(directory)
        val archive by lazy { HistoricalImageArchive(directory) }
        val recognized = LruCache(
            capacity = OCR_CACHE_CAPACITY,
            store = SingleFileCacheStore(
                file = directory.resolve("historical_image_ocr_v1.json"),
                keySerializer = String.serializer(),
                valueSerializer = CachedOcr.serializer(),
            ),
            deleteOnEvict = true,
            preloadFromStore = true,
        )
        private val thumbnailDirectory = directory.resolve("historical_image_thumbnails_v1")
        val thumbnails = LruCache(
            capacity = PREVIEW_CACHE_CAPACITY,
            store = PerKeyFileCacheStore(
                dir = thumbnailDirectory,
                keyCodec = Base64JsonKeyCodec(String.serializer()),
                valueSerializer = String.serializer(),
            ),
            deleteOnEvict = true,
        )
        val keys = LruCache(
            capacity = OCR_CACHE_CAPACITY,
            store = SingleFileCacheStore(
                file = directory.resolve("historical_image_keys_v1.json"),
                keySerializer = String.serializer(),
                valueSerializer = String.serializer(),
            ),
            deleteOnEvict = true,
            preloadFromStore = true,
        )
    }

    // Looking up an old photo must never trigger recognition or a network request.
    internal fun cachedTranscript(context: Context, url: String): String? {
        val file = resolveAttachment(context, url) ?: return null
        val cache = caches(context.applicationContext)
        val key = cache.keys.get(file.version.cacheKey) ?: return null
        return cache.recognized.get(key)?.takeIf { it.expiresAt > System.currentTimeMillis() }
            ?.transcript?.takeIf { it.isNotBlank() }
    }

    internal data class Projection(
        val previews: Map<String, HistoricalImagePreview> = emptyMap(),
        val pending: List<HistoricalImageCandidate> = emptyList(),
        val lockedOutcomes: Map<HistoricalImageSlotKey, LockedHistoricalImageOutcome> = emptyMap(),
        val lockedThumbnails: Map<String, String> = emptyMap(),
        val warmWaitTimedOut: Boolean = false,
    )

    suspend fun prepare(
        context: Context,
        conversationId: Uuid,
        messages: List<UIMessage>,
        protectReferencedImages: Boolean,
        compactVisionHistory: Boolean = false,
        preserveImageGenerationCalls: Boolean = false,
    ): Projection = withContext(Dispatchers.IO) {
        val slots = messages.historicalImageSlots(preserveImageGenerationCalls = preserveImageGenerationCalls)
        if (slots.isEmpty()) {
            return@withContext Projection(pending = historicalImageCandidates(
                messages, protectReferencedImages,
                compactVisionHistory = compactVisionHistory,
                preserveImageGenerationCalls = preserveImageGenerationCalls,
            ))
        }
        val recent = if (compactVisionHistory) slots.recentVisionSlots() else null
        val appContext = context.applicationContext
        val caches = caches(appContext)
        val locked = mutableMapOf<HistoricalImageSlotKey, LockedHistoricalImageOutcome>()
        val thumbnails = mutableMapOf<String, String>()
        val unlockedUrls = mutableSetOf<String>()
        val archived = mutableListOf<HistoricalImageSlotKey>()
        for (slot in slots) {
            if (recent != null && slot.position !in recent) {
                if (slot.useOcr) archived += slot.key
                continue
            }
            val decision = caches.locks.get(conversationId, slot.key)
            if (decision == null) {
                if (slot.key.url.startsWith("file://")) unlockedUrls += slot.key.url
                continue
            }
            locked[slot.key] = decision
            if (decision is LockedHistoricalImageOutcome.Thumbnail && decision.contentKey !in thumbnails) {
                lockedThumbnail(appContext, caches, slot.key.url, decision.contentKey, compactVisionHistory)?.let {
                    thumbnails[decision.contentKey] = it
                }
            }
        }
        if (archived.isNotEmpty()) {
            locked.putAll(caches.archive.resolve(conversationId, archived) { slot ->
                caches.locks.get(conversationId, slot)
                    ?: cachedTranscript(appContext, slot.url)?.let { LockedHistoricalImageOutcome.Ocr(it) }
                    ?: LockedHistoricalImageOutcome.Omitted
            })
        }
        val timedOut = unlockedUrls.isNotEmpty() && !awaitRecentWarmCache()
        val candidates = historicalImageCandidates(
            messages, protectReferencedImages, locked.keys, unlockedUrls,
            compactVisionHistory, preserveImageGenerationCalls,
        )
        val supplementUrl = messages.historicalImageSupplementUrl(protectReferencedImages)
        val previews = mutableMapOf<String, HistoricalImagePreview>()
        val missing = mutableListOf<HistoricalImageCandidate>()
        for (candidate in candidates) {
            if (compactVisionHistory && candidate.url == supplementUrl && candidate.url !in unlockedUrls &&
                slots.any { slot ->
                    val decision = locked[slot.key] as? LockedHistoricalImageOutcome.Thumbnail
                    slot.position in recent.orEmpty() && slot.key.url == candidate.url &&
                        decision != null && decision.contentKey in thumbnails
                }
            ) continue
            if (candidate.url !in unlockedUrls && candidate.url != supplementUrl) {
                missing += candidate
                continue
            }
            val image = resolveAttachment(appContext, candidate.url) ?: continue
            val identity = image.version.cacheKey
            val storedKey = caches.keys.get(identity)
            val key = keyFor(appContext, candidate, image, storedKey) ?: continue
            val shouldRecognize = image.shouldRecognize(candidate)
            val ocr = if (shouldRecognize) {
                caches.recognized.get(key)?.takeIf { it.expiresAt > System.currentTimeMillis() }
            } else null
            val needsThumbnail = candidate.needsThumbnail || ocr?.transcript.isNullOrBlank()
            val cacheKey = historicalThumbnailCacheKey(key, compactVisionHistory)
            val preview = prepareHistoricalImagePreview(
                key = key,
                transcript = ocr?.transcript,
                needsThumbnail = needsThumbnail,
                cachedThumbnail = if (needsThumbnail) caches.thumbnails.get(cacheKey) else null,
                encodeThumbnail = { runCatching { encodeHistoricalImageThumbnail(image.file, compactVisionHistory) }.getOrNull() },
                isCurrent = { resolveAttachment(appContext, candidate.url)?.version == image.version },
                cacheThumbnail = { caches.thumbnails.put(cacheKey, it, RESULT_CACHE_MS) },
            ) ?: continue
            if (storedKey == null) caches.keys.put(identity, key)
            if ((shouldRecognize && ocr == null) || (needsThumbnail && preview.thumbnailBase64 == null)) missing += candidate
            previews[candidate.url] = preview
            // A continuation may supply a new preview for the same URL after OCR completes.
            preview.thumbnailBase64?.let { thumbnails[key] = it }
        }
        Projection(previews, missing, locked, thumbnails, timedOut)
    }

    private fun lockedThumbnail(context: Context, caches: ImageCaches, url: String, key: String, compact: Boolean): String? {
        val cacheKey = historicalThumbnailCacheKey(key, compact)
        caches.thumbnails.get(cacheKey)?.takeIf { it.isNotEmpty() }?.let { return it }
        val image = resolveAttachment(context, url) ?: return null
        // A restored file at the same path must never populate another image's content key.
        val candidate = HistoricalImageCandidate(url, useOcr = false, needsThumbnail = true)
        if (keyFor(context, candidate, image, caches.keys.get(image.version.cacheKey)) != key) return null
        val encoded = runCatching { encodeHistoricalImageThumbnail(image.file, compact) }.getOrNull() ?: return null
        if (resolveAttachment(context, url)?.version != image.version) return null
        caches.thumbnails.put(cacheKey, encoded, RESULT_CACHE_MS)
        return encoded
    }

    suspend fun lockProjections(
        context: Context,
        conversationId: Uuid,
        newlyLocked: Map<HistoricalImageSlotKey, LockedHistoricalImageOutcome>,
        compactVisionHistory: Boolean = false,
    ): Projection? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val caches = caches(appContext)
        val conflicts = caches.locks.lock(conversationId, newlyLocked)
        if (conflicts.isEmpty()) return@withContext null
        val thumbnails = mutableMapOf<String, String>()
        for ((slot, winner) in conflicts) {
            if (winner is LockedHistoricalImageOutcome.Thumbnail) {
                lockedThumbnail(appContext, caches, slot.url, winner.contentKey, compactVisionHistory)?.let {
                    thumbnails[winner.contentKey] = it
                }
            }
        }
        Projection(lockedOutcomes = conflicts, lockedThumbnails = thumbnails)
    }

    fun warm(context: Context, candidates: List<HistoricalImageCandidate>) {
        if (candidates.isEmpty()) return
        warmCoordinator(context.applicationContext).enqueue(candidates)
    }

    private suspend fun awaitRecentWarmCache(): Boolean =
        synchronized(warmCoordinatorLock) { warmCoordinatorInstance }
            ?.awaitRecentCache(MAX_WARM_CACHE_WAIT_MS) ?: true

    private fun warmCoordinator(context: Context): HistoricalImageWarmCoordinator = synchronized(warmCoordinatorLock) {
        warmCoordinatorInstance ?: HistoricalImageWarmCoordinator(
            scope = get<AppScope>(),
            dispatcher = Dispatchers.IO,
            queue = HistoricalImageWarmQueue(),
            process = { candidate ->
                warmCandidate(context, candidate, caches(context))
            },
            onFailure = { failure -> Log.w(TAG, "warm_failed=${failure::class.simpleName}") },
        ).also { warmCoordinatorInstance = it }
    }

    private suspend fun warmCandidate(context: Context, candidate: HistoricalImageCandidate, caches: ImageCaches) {
        val image = resolveAttachment(context, candidate.url) ?: return
        val identity = image.version.cacheKey
        val storedKey = caches.keys.get(identity)
        val key = keyFor(context, candidate, image, storedKey) ?: return
        val storedOcr = caches.recognized.get(key)?.takeIf { it.expiresAt > System.currentTimeMillis() }
        val ocr = storedOcr ?: if (image.shouldRecognize(candidate)) recognizeForCache(image.file) else null
        val cacheKey = historicalThumbnailCacheKey(key, candidate.compact)
        val storedThumbnail = caches.thumbnails.get(cacheKey)
        val thumbnail = storedThumbnail ?: if (candidate.needsThumbnail || ocr?.transcript.isNullOrBlank()) {
            runCatching { encodeHistoricalImageThumbnail(image.file, candidate.compact) }.getOrNull().orEmpty()
        } else null
        if (resolveAttachment(context, candidate.url)?.version != image.version) return
        val now = System.currentTimeMillis()
        if (storedOcr == null && ocr != null) caches.recognized.put(key, ocr, ocr.expiresAt - now)
        val thumbnailTtl = if (thumbnail == "") FAILURE_CACHE_MS else RESULT_CACHE_MS
        if (storedThumbnail == null && thumbnail != null) caches.thumbnails.put(cacheKey, thumbnail, thumbnailTtl)
        if (storedKey == null) caches.keys.put(identity, key)
    }

    private fun keyFor(
        context: Context,
        candidate: HistoricalImageCandidate,
        image: Attachment,
        storedKey: String?,
    ): String? {
        validated[candidate.url]?.takeIf { it.version == image.version }?.let { return it.key }
        // Existing preview files use content hashes. The version index avoids rereading originals on later cold starts.
        val key = storedKey ?: contentKey(image.file) ?: return null
        if (resolveAttachment(context, candidate.url)?.version != image.version) return null
        validated[candidate.url] = ValidatedImage(image.version, key)
        return key
    }

    private fun resolveAttachment(context: Context, url: String): Attachment? = runCatching {
        val appFiles = context.filesDir.canonicalFile
        val file = File(url.toUri().path ?: return null).canonicalFile
        if (!file.toPath().startsWith(appFiles.toPath())) return null
        val stat = Os.stat(file.path)
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size !in 1..MAX_IMAGE_BYTES) return null
        // File identity and high-resolution change time invalidate same-path restores or rewrites.
        val preciseTimes = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1
        Attachment(file, FileVersion(
            device = stat.st_dev,
            inode = stat.st_ino,
            size = stat.st_size,
            modified = stat.st_mtime,
            modifiedNanos = if (preciseTimes) stat.st_mtim.tv_nsec else file.lastModified(),
            changed = stat.st_ctime,
            changedNanos = if (preciseTimes) stat.st_ctim.tv_nsec else 0,
        ))
    }.getOrNull()

    private fun Attachment.shouldRecognize(candidate: HistoricalImageCandidate): Boolean =
        candidate.useOcr && version.size >= MIN_IMAGE_BYTES && file.extension.lowercase() in ocrExtensions

    private fun contentKey(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                total += size
                if (total > MAX_IMAGE_BYTES) return null
                digest.update(buffer, 0, size)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    private suspend fun recognizeForCache(file: File): CachedOcr = try {
        val transcript = recognize(file).orEmpty()
        CachedOcr(transcript, System.currentTimeMillis() + RESULT_CACHE_MS)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w(TAG, "recognition_failed=${failure::class.simpleName}")
        CachedOcr("", System.currentTimeMillis() + FAILURE_CACHE_MS)
    }

    private suspend fun recognize(file: File): String? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > MAX_BITMAP_EDGE) {
            options.inSampleSize *= 2
        }
        val orientation = runCatching {
            ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val rotation = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            ExifInterface.ORIENTATION_NORMAL, ExifInterface.ORIENTATION_UNDEFINED -> 0
            else -> return null
        }
        options.inJustDecodeBounds = false
        val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return null
        val sideways = rotation == 90 || rotation == 270
        val width = if (sideways) bitmap.height else bitmap.width
        val height = if (sideways) bitmap.width else bitmap.height
        val result = suspendCancellableCoroutine<Text> { continuation ->
            try {
                recognizer.process(InputImage.fromBitmap(bitmap, rotation)).addOnCompleteListener { task ->
                    // ML Kit can still read the bitmap after the coroutine is cancelled.
                    bitmap.recycle()
                    if (task.isSuccessful) continuation.resume(task.result)
                    else continuation.resumeWithException(task.exception ?: IllegalStateException("OCR cancelled"))
                }
            } catch (failure: Exception) {
                bitmap.recycle()
                continuation.resumeWithException(failure)
            }
        }
        val lines = result.textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                line.boundingBox?.let { bounds ->
                    HistoricalImageOcrLine(line.text, bounds.width(), bounds.height(), bounds.top, bounds.bottom)
                }
            }
        }
        return historicalImageOcrTranscript(lines, width, height)
    }
}

internal class HistoricalImageWarmCoordinator(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val queue: HistoricalImageWarmQueue,
    private val process: suspend (HistoricalImageCandidate) -> Unit,
    private val onFailure: (Exception) -> Unit = {},
    // Lets a unit test interleave an enqueue after the empty check and before job completion.
    private val onQueueObservedEmpty: suspend () -> Unit = {},
) {
    private val lock = Any()
    private var worker: Job? = null

    fun enqueue(candidates: List<HistoricalImageCandidate>) {
        if (candidates.isEmpty()) return
        synchronized(lock) {
            queue.enqueue(candidates)
            if (worker?.isActive != true) startWorkerLocked()
        }
    }

    suspend fun awaitRecentCache(timeoutMs: Long): Boolean {
        val deadlineNanos = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000
        while (true) {
            val activeWorker = synchronized(lock) {
                if (worker?.isActive != true) {
                    worker = null
                    if (!queue.isEmpty()) startWorkerLocked()
                }
                worker
            } ?: return true
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000
            if (remainingMs <= 0) return false
            val completed = withTimeoutOrNull(remainingMs) {
                activeWorker.join()
                true
            } ?: false
            if (!completed) return false
        }
    }

    private fun startWorkerLocked() {
        val job = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
            while (true) {
                val candidate = synchronized(lock) { queue.takeNext() }
                if (candidate == null) {
                    onQueueObservedEmpty()
                    break
                }
                try {
                    process(candidate)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    onFailure(failure)
                }
            }
        }
        worker = job
        job.invokeOnCompletion { failure ->
            synchronized(lock) {
                if (worker === job) worker = null
                if (failure == null && !queue.isEmpty() && worker?.isActive != true) startWorkerLocked()
            }
        }
        job.start()
    }
}
