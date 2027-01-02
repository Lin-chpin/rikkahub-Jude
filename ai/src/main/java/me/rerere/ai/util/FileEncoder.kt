package me.rerere.ai.util

import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Base64
import android.util.Base64OutputStream
import androidx.core.net.toUri
import me.rerere.ai.ui.UIMessagePart
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64 as JavaBase64
import java.util.concurrent.TimeUnit

private val supportedTypes = setOf(
    "image/jpeg",
    "image/png",
    "image/gif",
    "image/webp",
)

data class EncodedImage(
    val base64: String,
    val mimeType: String
)

data class EncodedAudio(
    val base64: String,
    val mimeType: String,
    val format: String,
)

data class EncodedMedia(
    val base64: String,
    val mimeType: String,
)

internal enum class ExifTransformType {
    NONE,
    FLIP_HORIZONTAL,
    ROTATE_180,
    FLIP_VERTICAL,
    TRANSPOSE,
    ROTATE_90,
    TRANSVERSE,
    ROTATE_270,
}

internal fun mapExifOrientationToTransform(orientation: Int): ExifTransformType = when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransformType.FLIP_HORIZONTAL
    ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransformType.ROTATE_180
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTransformType.FLIP_VERTICAL
    ExifInterface.ORIENTATION_TRANSPOSE -> ExifTransformType.TRANSPOSE
    ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransformType.ROTATE_90
    ExifInterface.ORIENTATION_TRANSVERSE -> ExifTransformType.TRANSVERSE
    ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransformType.ROTATE_270
    ExifInterface.ORIENTATION_NORMAL,
    ExifInterface.ORIENTATION_UNDEFINED
    -> ExifTransformType.NONE

    else -> ExifTransformType.NONE
}

private val imageFileEncoder = ImageFileEncoder()

internal class ImageFileEncoder(
    private val maxEntries: Int = 16,
    private val maxBase64Chars: Int = 4 * 1024 * 1024,
    private val encode: (File) -> EncodedImage = { file ->
        val (payload, mimeType) = file.compressAndEncode(file.guessMimeType().getOrThrow())
        EncodedImage(payload, mimeType)
    },
) {
    private data class Key(val canonicalPath: String, val size: Long, val lastModifiedNanos: Long)

    private val cache = LinkedHashMap<Key, EncodedImage>(16, 0.75f, true)
    // 按路径分组，避免重复解码同一张图，也避免压缩期间持有全局缓存锁。
    private val encodeLocks = Array(16) { Any() }

    fun encodeBase64(file: File, withPrefix: Boolean): EncodedImage {
        val image = load(file)
        return if (withPrefix) image.copy(base64 = "data:${image.mimeType};base64,${image.base64}") else image
    }

    private fun load(file: File): EncodedImage {
        val canonical = try {
            file.canonicalFile
        } catch (_: IOException) {
            return encode(file)
        }
        val lock = encodeLocks[(canonical.hashCode() and Int.MAX_VALUE) % encodeLocks.size]
        synchronized(lock) {
            val key = canonical.cacheKey() ?: return encode(canonical)
            synchronized(cache) { cache[key] }?.let { return it }
            val image = encode(canonical)
            // 编码过程中被覆盖的文件不能把新内容写入旧版本的缓存。
            if (image.base64.length in 1..maxBase64Chars && key == canonical.cacheKey()) {
                store(key, image)
            }
            return image
        }
    }

    private fun store(key: Key, image: EncodedImage) = synchronized(cache) {
        cache[key] = image
        var chars = cache.values.sumOf { it.base64.length }
        val oldest = cache.values.iterator()
        while (cache.size > maxEntries || chars > maxBase64Chars) {
            chars -= oldest.next().base64.length
            oldest.remove()
        }
    }

    private fun File.cacheKey(): Key? = try {
        val attrs = Files.readAttributes(toPath(), BasicFileAttributes::class.java)
        if (attrs.isRegularFile) Key(path, attrs.size(), attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS)) else null
    } catch (_: IOException) {
        null
    }
}

private class MediaSizeException(message: String) : IllegalArgumentException(message)

private enum class InlineMediaLimit(private val label: String, private val mib: Int) {
    GIF("GIF", 10),
    VIDEO("视频", 20);

    fun checkBytes(bytes: Long) {
        if (bytes > mib * 1024L * 1024) throw MediaSizeException("$label 超过 $mib MiB，请压缩后再发送。")
    }

    fun checkDataUrl(url: String, comma: Int) {
        require(comma >= 0) { "Missing data URL payload" }
        val padding = when {
            url.endsWith("==") -> 2
            url.endsWith("=") -> 1
            else -> 0
        }
        checkBytes((url.length - comma - 1 - padding) * 3L / 4)
    }
}

// Providers can omit an unreadable image, but must surface an intentional size rejection.
private inline fun <T> encodeInlineMedia(block: () -> T): Result<T> = runCatching(block).onFailure {
    if (it is MediaSizeException || it is java.util.concurrent.CancellationException) throw it
}

fun UIMessagePart.Image.encodeBase64(withPrefix: Boolean = true): Result<EncodedImage> = encodeInlineMedia {
    // A locked history thumbnail must still work if the original has since been removed.
    historicalThumbnailBase64?.let { jpeg ->
        require(jpeg.isNotEmpty()) { "Empty historical image thumbnail" }
        return@encodeInlineMedia EncodedImage(if (withPrefix) "data:image/jpeg;base64,$jpeg" else jpeg, "image/jpeg")
    }
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            imageFileEncoder.encodeBase64(file, withPrefix)
        }

        url.startsWith("data:", ignoreCase = true) -> {
            val comma = url.indexOf(',')
            val header = url.substring(5, if (comma >= 0) comma else url.length)
            val mimeType = header.substringBefore(';').trim().lowercase().ifEmpty { "image/jpeg" }
            if (mimeType == "image/gif") InlineMediaLimit.GIF.checkDataUrl(url, comma)
            val payload = if (withPrefix) {
                url
            } else {
                require(comma >= 0 && header.endsWith(";base64", ignoreCase = true)) {
                    "Missing Base64 marker in image data URL"
                }
                url.substring(comma + 1).trim().also {
                    require(it.isNotEmpty()) { "Empty image data URL payload" }
                }
            }
            EncodedImage(base64 = payload, mimeType = mimeType)
        }
        this.url.startsWith("http") -> {
            // HTTP URL 无法确定 mime type，默认使用 image/png
            EncodedImage(base64 = url, mimeType = "image/png")
        }
        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

fun UIMessagePart.Video.encodeMedia(withPrefix: Boolean = true): Result<EncodedMedia> = encodeInlineMedia {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val headerBytes = file.readHeaderBytes()
            val mimeType = guessVideoMimeType(file.name, headerBytes)
            val encoded = file.encodeToBase64Streaming(InlineMediaLimit.VIDEO)
            EncodedMedia(
                base64 = if (withPrefix) "data:$mimeType;base64,$encoded" else encoded,
                mimeType = mimeType,
            )
        }

        this.url.startsWith("data:") -> {
            val comma = url.indexOf(',')
            InlineMediaLimit.VIDEO.checkDataUrl(url, comma)
            val mimeType = url.substring(5, comma).substringBefore(';').ifBlank { "video/mp4" }
            val payload = if (withPrefix) {
                url
            } else {
                url.substringAfter("base64,", missingDelimiterValue = "")
                    .ifBlank { throw IllegalArgumentException("Invalid video data URL") }
            }
            EncodedMedia(base64 = payload, mimeType = mimeType)
        }

        this.url.startsWith("http://") || this.url.startsWith("https://") -> {
            EncodedMedia(
                base64 = url,
                mimeType = guessVideoMimeType(url.substringBefore('?')),
            )
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

fun UIMessagePart.Video.encodeBase64(withPrefix: Boolean = true): Result<String> =
    encodeMedia(withPrefix).map { it.base64 }

private fun File.readHeaderBytes(maxBytes: Int = 64): ByteArray = runCatching {
    inputStream().use { input ->
        val buffer = ByteArray(maxBytes)
        val read = input.read(buffer)
        if (read <= 0) ByteArray(0) else buffer.copyOf(read)
    }
}.getOrDefault(ByteArray(0))

internal fun guessVideoMimeType(fileName: String, headerBytes: ByteArray? = null): String {
    val cleanName = fileName.substringBefore('?').substringBefore('#')
    val ext = cleanName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
    when (ext) {
        "mp4" -> return "video/mp4"
        "webm" -> return "video/webm"
        "mov" -> return "video/quicktime"
        "mkv" -> return "video/x-matroska"
        "3gp" -> return "video/3gpp"
        "avi" -> return "video/x-msvideo"
        "m4v" -> return "video/x-m4v"
    }
    if (headerBytes != null) {
        if (headerBytes.size >= 12 &&
            headerBytes.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp"
        ) {
            val brand = headerBytes.copyOfRange(8, 12).toString(Charsets.US_ASCII)
            return if (brand == "qt  ") "video/quicktime" else "video/mp4"
        }
        if (headerBytes.size >= 4 &&
            headerBytes[0] == 0x1A.toByte() &&
            headerBytes[1] == 0x45.toByte() &&
            headerBytes[2] == 0xDF.toByte() &&
            headerBytes[3] == 0xA3.toByte()
        ) {
            val ascii = headerBytes.toString(Charsets.ISO_8859_1).lowercase()
            return if (ascii.contains("matroska")) "video/x-matroska" else "video/webm"
        }
        if (headerBytes.size >= 12 &&
            headerBytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
            headerBytes.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "AVI "
        ) {
            return "video/x-msvideo"
        }
    }
    return "video/mp4"
}

fun UIMessagePart.Audio.encodeAudioBase64(withPrefix: Boolean = false): Result<EncodedAudio> = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val (mimeType, format) = file.guessAudioFormat()
            val encoded = file.encodeToBase64Streaming()
            EncodedAudio(
                base64 = if (withPrefix) "data:$mimeType;base64,$encoded" else encoded,
                mimeType = mimeType,
                format = format,
            )
        }

        this.url.startsWith("data:audio/", ignoreCase = true) -> {
            val mimeType = url.substringAfter("data:").substringBefore(";").lowercase()
            val raw = url.substringAfter("base64,", "")
            val format = audioFormatFromMime(mimeType)
            EncodedAudio(
                base64 = if (withPrefix) url else raw,
                mimeType = mimeType,
                format = format,
            )
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

fun UIMessagePart.Audio.encodeBase64(withPrefix: Boolean = true): Result<String> =
    encodeAudioBase64(withPrefix = withPrefix).map { it.base64 }

// 失败信息会进入用户可见的错误链，不能带上本地路径或内联音频。
class AudioEncodingException internal constructor(message: String) : IllegalStateException(message)

internal fun UIMessagePart.Audio.encodeResponsesAudioUrl(): String {
    if (url.startsWith("data:audio/", ignoreCase = true)) {
        return normalizeResponsesAudioUrl(url)
    }

    if (!url.startsWith("file:")) throw AudioEncodingException("无法读取该音频来源，请选择本地音频文件。")
    val file = try {
        File(URI.create(url))
    } catch (_: IllegalArgumentException) {
        throw AudioEncodingException("音频文件地址无效。")
    }
    try {
        if (!file.isFile) throw AudioEncodingException("音频文件不存在或无法访问。")
        if (file.length() == 0L) throw AudioEncodingException("音频文件为空。")
        val mime = file.detectAudioFormat()?.first
            ?: if (file.extension.equals("webm", ignoreCase = true)) "audio/webm" else null
        return when (mime) {
            "audio/wav", "audio/mpeg", "audio/mp4", "audio/ogg", "audio/webm" -> {
                val data = ByteArrayOutputStream()
                data.write("data:$mime;base64,".toByteArray(Charsets.US_ASCII))
                JavaBase64.getEncoder().wrap(data).use { encoded ->
                    file.inputStream().use { input ->
                        if (input.copyTo(encoded) == 0L) throw AudioEncodingException("音频文件为空。")
                    }
                }
                data.toString(Charsets.ISO_8859_1.name())
            }
            else -> {
                val wav = decodeAudioFileToWavBytes(file)
                    ?: throw AudioEncodingException("无法将该音频解码为 WAV，请检查文件格式。")
                "data:audio/wav;base64,${JavaBase64.getEncoder().encodeToString(wav)}"
            }
        }
    } catch (_: IOException) {
        throw AudioEncodingException("读取音频文件失败。")
    } catch (_: SecurityException) {
        throw AudioEncodingException("没有权限读取音频文件。")
    }
}

private fun normalizeResponsesAudioUrl(url: String): String {
    val header = url.substringBefore(',', "").lowercase()
    if (!header.endsWith(";base64")) throw AudioEncodingException("音频数据缺少 Base64 编码标记。")
    val mime = when (header.substringAfter(':').substringBefore(';')) {
        "audio/wav", "audio/wave", "audio/x-wav" -> "audio/wav"
        "audio/mpeg", "audio/mp3" -> "audio/mpeg"
        "audio/mp4", "audio/m4a", "audio/x-m4a" -> "audio/mp4"
        "audio/ogg", "audio/opus" -> "audio/ogg"
        "audio/webm" -> "audio/webm"
        else -> throw AudioEncodingException("该音频数据格式无法直接发送，请换用 WAV 或 MP3。")
    }
    val payload = url.substringAfter(',')
    try {
        if (JavaBase64.getDecoder().decode(payload).isEmpty()) throw AudioEncodingException("音频数据为空。")
    } catch (_: IllegalArgumentException) {
        throw AudioEncodingException("音频数据的 Base64 编码无效。")
    }
    return "data:$mime;base64,$payload"
}

// 旧通道对无法识别的文件沿用 MP4 默认值，Responses 必须先尝试解码。
fun File.guessAudioFormat(): Pair<String, String> = detectAudioFormat() ?: ("audio/mp4" to "mp4")

private fun File.detectAudioFormat(): Pair<String, String>? {
    val header = ByteArray(16)
    val read = runCatching {
        inputStream().use { it.read(header) }
    }.getOrDefault(0)
    if (read >= 12) {
        val riff = String(header, 0, 4, Charsets.US_ASCII)
        val wave = String(header, 8, 4, Charsets.US_ASCII)
        if (riff == "RIFF" && wave == "WAVE") return "audio/wav" to "wav"
        val ftyp = String(header, 4, 4, Charsets.US_ASCII)
        if (ftyp == "ftyp") return "audio/mp4" to "mp4"
        if (String(header, 0, 4, Charsets.US_ASCII) == "OggS") return "audio/ogg" to "ogg"
        if (String(header, 0, 4, Charsets.US_ASCII) == "fLaC") return "audio/flac" to "flac"
    }
    if (read >= 3 && String(header, 0, 3, Charsets.US_ASCII) == "ID3") {
        return "audio/mpeg" to "mp3"
    }
    if (read >= 2 && (header[0].toInt() and 0xFF) == 0xFF) {
        val second = header[1].toInt() and 0xFF
        if ((second and 0xF6) == 0xF0) return "audio/aac" to "aac"
        if ((second and 0xE0) == 0xE0) return "audio/mpeg" to "mp3"
    }
    return when (extension.lowercase()) {
        "wav", "wave" -> "audio/wav" to "wav"
        "m4a", "mp4" -> "audio/mp4" to "mp4"
        "aac" -> "audio/aac" to "aac"
        "ogg", "oga", "opus" -> "audio/ogg" to "ogg"
        "mp3", "mpeg" -> "audio/mpeg" to "mp3"
        "flac" -> "audio/flac" to "flac"
        else -> null
    }
}

private fun audioFormatFromMime(mimeType: String): String = when (mimeType.lowercase()) {
    "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
    "audio/mpeg", "audio/mp3" -> "mp3"
    "audio/mp4", "audio/x-m4a", "audio/m4a" -> "mp4"
    "audio/aac" -> "aac"
    "audio/ogg", "audio/opus" -> "ogg"
    "audio/flac" -> "flac"
    else -> "mp4"
}

/**
 * Decodes a local audio file to 16kHz mono 16-bit PCM WAV bytes.
 * Returns raw bytes unchanged when the file is already WAV.
 * Returns null if decoding fails or Android codecs are unavailable.
 */
fun decodeAudioFileToWavBytes(file: File): ByteArray? = runCatching {
    if (!file.exists() || file.length() == 0L) return null
    val (_, format) = file.guessAudioFormat()
    if (format == "wav") return file.readBytes()
    val pcm = decodeAudioFileToPcm16kMono(file) ?: return null
    wrapPcmAsWav(pcm, sampleRate = 16_000, channels = 1)
}.getOrNull()

fun decodeAudioFileToPcm16kMono(file: File): ByteArray? = runCatching {
    if (!file.exists() || file.length() == 0L) return null
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(file.absolutePath)
        var trackIndex = -1
        var inputFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = i
                inputFormat = fmt
                break
            }
        }
        if (trackIndex < 0 || inputFormat == null) return null
        val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
        extractor.selectTrack(trackIndex)
        codec = MediaCodec.createDecoderByType(mime)
        codec.configure(inputFormat, null, null, 0)
        codec.start()

        val pcmOut = ByteArrayOutputStream()
        val bufferInfo = MediaCodec.BufferInfo()
        var srcSampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var srcChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var inputDone = false
        var outputDone = false
        val timeoutUs = 10_000L

        while (!outputDone) {
            if (!inputDone) {
                val inputIndex = codec.dequeueInputBuffer(timeoutUs)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)
                    val sampleSize = if (inputBuffer != null) extractor.readSampleData(inputBuffer, 0) else -1
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, sampleSize, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                }
                outputIndex >= 0 -> {
                    val outBuffer = codec.getOutputBuffer(outputIndex)
                    if (outBuffer != null && bufferInfo.size > 0) {
                        outBuffer.position(bufferInfo.offset)
                        outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        val chunk = ByteArray(bufferInfo.size)
                        outBuffer.get(chunk)
                        pcmOut.write(chunk)
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
        }
        val raw = pcmOut.toByteArray()
        if (raw.isEmpty()) return null
        resamplePcm16ToMono16k(raw, srcSampleRate, srcChannels)
    } finally {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor.release() }
    }
}.getOrNull()

private fun resamplePcm16ToMono16k(pcm: ByteArray, srcRate: Int, srcChannels: Int): ByteArray {
    val channels = srcChannels.coerceAtLeast(1)
    val totalFrames = pcm.size / (2 * channels)
    if (totalFrames <= 0) return ByteArray(0)
    val mono = ShortArray(totalFrames) { frame ->
        var sum = 0
        val base = frame * channels * 2
        for (ch in 0 until channels) {
            val idx = base + ch * 2
            val sample = ((pcm[idx + 1].toInt() shl 8) or (pcm[idx].toInt() and 0xFF)).toShort()
            sum += sample
        }
        (sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
    val targetRate = 16_000
    val outSamples = if (srcRate == targetRate || srcRate <= 0) {
        mono
    } else {
        val outLen = ((totalFrames.toLong() * targetRate) / srcRate).toInt().coerceAtLeast(1)
        val ratio = srcRate.toDouble() / targetRate.toDouble()
        ShortArray(outLen) { i ->
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, mono.lastIndex)
            val idx1 = (idx0 + 1).coerceAtMost(mono.lastIndex)
            val frac = srcPos - idx0
            (mono[idx0] + (mono[idx1] - mono[idx0]) * frac)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }
    val out = ByteArray(outSamples.size * 2)
    for (i in outSamples.indices) {
        val s = outSamples[i].toInt()
        out[i * 2] = (s and 0xFF).toByte()
        out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
    }
    return out
}

fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int = 16_000, channels: Int = 1, bitsPerSample: Int = 16): ByteArray {
    val byteRate = sampleRate * channels * bitsPerSample / 8
    val blockAlign = channels * bitsPerSample / 8
    val dataSize = pcm.size
    val totalDataLen = dataSize + 36
    val header = ByteArray(44)
    fun putAscii(offset: Int, value: String) {
        for (i in value.indices) header[offset + i] = value[i].code.toByte()
    }
    fun putIntLE(offset: Int, v: Int) {
        header[offset] = (v and 0xFF).toByte()
        header[offset + 1] = ((v shr 8) and 0xFF).toByte()
        header[offset + 2] = ((v shr 16) and 0xFF).toByte()
        header[offset + 3] = ((v shr 24) and 0xFF).toByte()
    }
    fun putShortLE(offset: Int, v: Int) {
        header[offset] = (v and 0xFF).toByte()
        header[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }
    putAscii(0, "RIFF")
    putIntLE(4, totalDataLen)
    putAscii(8, "WAVE")
    putAscii(12, "fmt ")
    putIntLE(16, 16)
    putShortLE(20, 1) // PCM
    putShortLE(22, channels)
    putIntLE(24, sampleRate)
    putIntLE(28, byteRate)
    putShortLE(32, blockAlign)
    putShortLE(34, bitsPerSample)
    putAscii(36, "data")
    putIntLE(40, dataSize)
    return header + pcm
}

private fun File.compressAndEncode(
    mimeType: String,
    maxDimension: Int = 10_000,
    maxPixels: Long = 16_000_000L,
    quality: Int = 85
): Pair<String, String> {
    // GIF 保持原样（可能是动图）
    if (mimeType == "image/gif") {
        return Pair(encodeToBase64Streaming(InlineMediaLimit.GIF), mimeType)
    }

    // 读取图片尺寸
    val options = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeFile(absolutePath, options)

    options.inSampleSize = calculateImageInSampleSize(
        width = options.outWidth,
        height = options.outHeight,
        maxDimension = maxDimension,
        maxPixels = maxPixels
    )
    options.inJustDecodeBounds = false

    val bitmap = BitmapFactory.decodeFile(absolutePath, options)
        ?: throw IllegalArgumentException("Failed to decode image: $absolutePath")
    val normalizedBitmap = normalizeByExif(bitmap)
    if (normalizedBitmap !== bitmap) bitmap.recycle()

    return try {
        val byteArrayOutputStream = ByteArrayOutputStream()
        // 强制使用 JPEG 格式，因为很多提供商不支持 webp
        Base64OutputStream(byteArrayOutputStream, Base64.NO_WRAP).use { base64Stream ->
            check(normalizedBitmap.compress(Bitmap.CompressFormat.JPEG, quality, base64Stream)) {
                "Failed to compress image"
            }
        }
        Pair(byteArrayOutputStream.toString(Charsets.ISO_8859_1.name()), "image/jpeg")
    } finally {
        normalizedBitmap.recycle()
    }
}

internal fun File.normalizeByExif(bitmap: Bitmap): Bitmap {
    val orientation = runCatching {
        ExifInterface(absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val transform = mapExifOrientationToTransform(orientation)
    return applyExifTransform(bitmap, transform)
}

private fun applyExifTransform(bitmap: Bitmap, transform: ExifTransformType): Bitmap {
    if (transform == ExifTransformType.NONE) return bitmap

    val matrix = Matrix()
    when (transform) {
        ExifTransformType.NONE -> return bitmap
        ExifTransformType.FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifTransformType.ROTATE_180 -> matrix.setRotate(180f)
        ExifTransformType.FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifTransformType.TRANSPOSE -> {
            matrix.setRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_90 -> matrix.setRotate(90f)
        ExifTransformType.TRANSVERSE -> {
            matrix.setRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_270 -> matrix.setRotate(270f)
    }

    return runCatching {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrElse { bitmap }
}

private fun File.encodeToBase64Streaming(limit: InlineMediaLimit? = null): String {
    limit?.checkBytes(length())
    val byteArrayOutputStream = ByteArrayOutputStream()
    Base64OutputStream(byteArrayOutputStream, Base64.NO_WRAP).use { base64Stream ->
        inputStream().use { input ->
            val buffer = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                limit?.checkBytes(total)
                base64Stream.write(buffer, 0, count)
            }
        }
    }
    return byteArrayOutputStream.toString(Charsets.ISO_8859_1.name())
}

internal fun calculateImageInSampleSize(
    width: Int,
    height: Int,
    maxDimension: Int,
    maxPixels: Long
): Int {
    if (width <= 0 || height <= 0) return 1

    var inSampleSize = 1
    while (
        (height / inSampleSize) > maxDimension ||
        (width / inSampleSize) > maxDimension ||
        (width.toLong() / inSampleSize) * (height.toLong() / inSampleSize) > maxPixels
    ) {
        inSampleSize *= 2
    }
    return inSampleSize
}

private fun File.guessMimeType(): Result<String> = runCatching {
    inputStream().use { input ->
        val bytes = ByteArray(16)
        val read = input.read(bytes)
        if (read < 12) error("File too short to determine MIME type")

        // 判断 HEIC 格式：包含 "ftypheic"
        if (bytes.copyOfRange(4, 12).toString(Charsets.US_ASCII) == "ftypheic") {
            return@runCatching "image/heic"
        }

        // 判断 JPEG 格式：开头为 0xFF 0xD8
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            return@runCatching "image/jpeg"
        }

        // 判断 PNG 格式：开头为 89 50 4E 47 0D 0A 1A 0A
        if (bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        ) {
            return@runCatching "image/png"
        }

        // 判断WebP格式：开头为 "RIFF" + 4字节长度 + "WEBP"
        if (bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" && bytes.copyOfRange(8, 12)
                .toString(Charsets.US_ASCII) == "WEBP"
        ) {
            return@runCatching "image/webp"
        }

        // 判断 GIF 格式：开头为 "GIF89a" 或 "GIF87a"
        val header = bytes.copyOfRange(0, 6).toString(Charsets.US_ASCII)
        if (header == "GIF89a" || header == "GIF87a") {
            return@runCatching "image/gif"
        }

        error(
            "Failed to guess MIME type: $header, ${
                bytes.joinToString(",") {
                    it.toUByte().toString()
                }
            }"
        )
    }
}
