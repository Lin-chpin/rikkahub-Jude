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

internal object HistoricalImageOcr : KoinComponent {
    private const val TAG = "HistoricalImageOcr"
    private const val MIN_IMAGE_BYTES = 32L * 1024
    private const val MAX_IMAGE_BYTES = 24L * 1024 * 1024
    private const val MAX_BITMAP_EDGE = 2_048
    private const val OCR_CACHE_CAPACITY = 256
    private const val PREVIEW_CACHE_CAPACITY = 96
    private const val RESULT_CACHE_MS = 3L * 24 * 60 * 60 * 1_000
    private const val FAILURE_CACHE_MS = 5L * 60 * 1_000
    private const val MAX_WARM_CACHE_WAIT_MS = 500L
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
        val mayHaveUnindexedPreviews = recognized.size() != 0 ||
            thumbnailDirectory.list()?.any { it.endsWith(".json") } == true
    }

    internal data class Projection(
        val previews: Map<String, HistoricalImagePreview> = emptyMap(),
        val pending: List<HistoricalImageCandidate> = emptyList(),
    )

    suspend fun prepare(context: Context, messages: List<UIMessage>, protectReferencedImages: Boolean): Projection {
        val candidates = historicalImageCandidates(messages, protectReferencedImages)
        if (candidates.isEmpty()) return Projection()
        awaitRecentWarmCache()
        val projectableUrls = historicalImageProjectionUrls(messages)
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            val caches = caches(appContext)
            val previews = mutableMapOf<String, HistoricalImagePreview>()
            val missing = mutableListOf<HistoricalImageCandidate>()
            for (candidate in candidates) {
                if (candidate.url !in projectableUrls) {
                    missing += candidate
                    continue
                }
                val image = resolveAttachment(appContext, candidate.url) ?: continue
                val identity = image.version.cacheKey
                val storedKey = caches.keys.get(identity)
                if (storedKey == null && !caches.mayHaveUnindexedPreviews && !candidate.needsThumbnail) {
                    missing += candidate
                    continue
                }
                val key = keyFor(appContext, candidate, image, storedKey) ?: continue
                val shouldRecognize = image.shouldRecognize(candidate)
                val ocr = if (shouldRecognize) {
                    caches.recognized.get(key)?.takeIf { it.expiresAt > System.currentTimeMillis() }
                } else null
                val needsThumbnail = candidate.needsThumbnail || ocr?.transcript.isNullOrBlank()
                val thumbnail = if (needsThumbnail) {
                    caches.thumbnails.get(key) ?: runCatching { encodeHistoricalImageThumbnail(image.file) }
                        .getOrNull()
                        ?.also { caches.thumbnails.put(key, it, RESULT_CACHE_MS) }
                } else null
                if (storedKey == null && thumbnail != null) caches.keys.put(identity, key)
                if (storedKey == null || (shouldRecognize && ocr == null) || (needsThumbnail && thumbnail == null)) {
                    missing += candidate
                }
                if (resolveAttachment(appContext, candidate.url)?.version == image.version) {
                    previews[candidate.url] = HistoricalImagePreview(ocr?.transcript, thumbnail)
                }
            }
            Projection(previews, missing)
        }
    }

    fun warm(context: Context, candidates: List<HistoricalImageCandidate>) {
        if (candidates.isEmpty()) return
        warmCoordinator(context.applicationContext).enqueue(candidates)
    }

    private suspend fun awaitRecentWarmCache() {
        synchronized(warmCoordinatorLock) { warmCoordinatorInstance }
            ?.awaitRecentCache(MAX_WARM_CACHE_WAIT_MS)
    }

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
        val storedThumbnail = caches.thumbnails.get(key)
        val thumbnail = storedThumbnail ?: if (candidate.needsThumbnail || ocr?.transcript.isNullOrBlank()) {
            runCatching { encodeHistoricalImageThumbnail(image.file) }.getOrNull().orEmpty()
        } else null
        if (resolveAttachment(context, candidate.url)?.version != image.version) return
        val now = System.currentTimeMillis()
        if (storedOcr == null && ocr != null) caches.recognized.put(key, ocr, ocr.expiresAt - now)
        val thumbnailTtl = if (thumbnail == "") FAILURE_CACHE_MS else RESULT_CACHE_MS
        if (storedThumbnail == null && thumbnail != null) caches.thumbnails.put(key, thumbnail, thumbnailTtl)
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
