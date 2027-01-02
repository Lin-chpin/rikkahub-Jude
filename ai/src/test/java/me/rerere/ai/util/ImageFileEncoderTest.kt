package me.rerere.ai.util

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ImageFileEncoderTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun rejectsOversizedAnimationBeforeDecodingOrReadingPayload() {
        val gif = files.newFile("private.gif")
        java.io.RandomAccessFile(gif, "rw").use {
            it.writeBytes("GIF89a")
            it.setLength(10L * 1024 * 1024 + 1)
        }
        val failure = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ImageFileEncoder().encodeBase64(gif, false)
        }
        assertTrue(failure.message.orEmpty().contains("10 MiB"))
    }

    @Test
    fun rejectsOversizedVideoDataBeforeCopyingPayload() {
        val video = UIMessagePart.Video("data:video/mp4;base64," + "A".repeat(28 * 1024 * 1024))
        val failure = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            video.encodeMedia(withPrefix = false)
        }
        assertTrue(failure.message.orEmpty().contains("20 MiB"))
    }

    @Test
    fun canonicalAliasesShareRawPayloadAndOutputMimeTypeAcrossPrefixModes() {
        val file = files.newFile("image.png")
        var calls = 0
        val encoder = ImageFileEncoder {
            calls++
            EncodedImage("YWJj", "image/jpeg")
        }
        val alias = File(files.root, "./image.png")
        assertEquals(EncodedImage("data:image/jpeg;base64,YWJj", "image/jpeg"), encoder.encodeBase64(alias, true))
        assertEquals(EncodedImage("YWJj", "image/jpeg"), encoder.encodeBase64(file, false))
        assertEquals(1, calls)
    }

    @Test
    fun fileSizeAndSubMillisecondModificationInvalidateCachedImages() {
        val file = files.newFile()
        val encoder = ImageFileEncoder { EncodedImage(it.readText(), "image/gif") }
        val path = file.toPath()
        val original = FileTime.fromMillis(1_700_000_000_000L)
        file.writeText("AAAA")
        Files.setLastModifiedTime(path, original)
        assertEquals("AAAA", encoder.encodeBase64(file, false).base64)

        file.writeText("BBBBBBBB")
        Files.setLastModifiedTime(path, original)
        assertEquals("BBBBBBBB", encoder.encodeBase64(file, false).base64)

        file.writeText("CCCCCCCC")
        val later = FileTime.from(original.to(TimeUnit.NANOSECONDS) + 500_000, TimeUnit.NANOSECONDS)
        Files.setLastModifiedTime(path, later)
        if (Files.getLastModifiedTime(path) == original) {
            // 低精度文件系统只能验证较大的时间差。
            Files.setLastModifiedTime(path, FileTime.fromMillis(original.toMillis() + 2_000))
        }
        assertEquals("CCCCCCCC", encoder.encodeBase64(file, false).base64)
        assertTrue(file.delete())
        assertTrue(runCatching { encoder.encodeBase64(file, false) }.isFailure)
    }

    @Test
    fun failuresAndFilesChangedDuringEncodingAreNotCached() {
        val file = files.newFile()
        val original = Files.getLastModifiedTime(file.toPath())
        var calls = 0
        val encoder = ImageFileEncoder {
            when (++calls) {
                1 -> error("decode failed")
                2 -> it.writeText("changed")
            }
            EncodedImage("payload$calls", "image/jpeg")
        }
        assertTrue(runCatching { encoder.encodeBase64(file, false) }.isFailure)
        assertEquals("payload2", encoder.encodeBase64(file, false).base64)
        file.writeText("")
        Files.setLastModifiedTime(file.toPath(), original)
        assertEquals("payload3", encoder.encodeBase64(file, false).base64)
    }

    @Test
    fun evictsByAccessOrderAndSkipsOversizedImages() {
        val first = files.newFile("a")
        val second = files.newFile("b")
        val third = files.newFile("c")
        val large = files.newFile("large")
        for ((entries, chars) in listOf(2 to 100, 10 to 8)) {
            val calls = mutableListOf<File>()
            val encoder = ImageFileEncoder(entries, chars) {
                calls += it
                EncodedImage("AAAA".repeat(if (it.name == "large") 30 else 1), "image/gif")
            }
            for (file in listOf(first, second, first, third, large, large, first, second)) {
                encoder.encodeBase64(file, false)
            }
            assertEquals(listOf(first, second, third, large, large, second).map { it.canonicalFile }, calls)
        }
    }

    @Test
    fun concurrentRequestsShareAnEncoding() {
        val file = files.newFile()
        val calls = AtomicInteger()
        val start = CyclicBarrier(4)
        val encoder = ImageFileEncoder {
            calls.incrementAndGet()
            EncodedImage("YWJj", "image/jpeg")
        }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val results = List(4) {
                pool.submit<String> {
                    start.await(5, TimeUnit.SECONDS)
                    encoder.encodeBase64(file, false).base64
                }
            }
            results.forEach { assertEquals("YWJj", it.get(5, TimeUnit.SECONDS)) }
            assertEquals(1, calls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun callFrameReturnsOnlyJpegPayloadForGeminiAndClaude() {
        val frame = UIMessagePart.Image("data:image/jpeg;base64,/9j/2Q==")
        assertEquals(EncodedImage("/9j/2Q==", "image/jpeg"), frame.encodeBase64(withPrefix = false).getOrThrow())
    }

    @Test
    fun openAiKeepsTheCompletePngUri() {
        val uri = "data:image/png;base64,iVBORw0KGgo="
        val image = UIMessagePart.Image(uri)
        assertEquals(EncodedImage(uri, "image/png"), image.encodeBase64(withPrefix = true).getOrThrow())
        assertEquals(uri, image.encodeBase64().getOrThrow().base64)
    }

    @Test
    fun normalizesOnlyTheMimeTypeAndDefaultsToJpeg() {
        val uri = "DATA:IMAGE/JPEG;BASE64,aBcD"
        val expected = EncodedImage("aBcD", "image/jpeg")
        for (input in listOf(uri, "data:;base64,aBcD", "Data:Image/Jpeg;charset=utf-8;Base64,aBcD")) {
            assertEquals(expected, UIMessagePart.Image(input).encodeBase64(false).getOrThrow())
        }
        assertEquals(EncodedImage(uri, "image/jpeg"), UIMessagePart.Image(uri).encodeBase64().getOrThrow())
    }

    @Test
    fun rejectsMissingMarkerOrEmptyPayloadWhenRawBase64IsRequired() {
        for (uri in listOf("data:image/jpeg,abc", "data:image/jpeg;base64", "data:image/jpeg;base64,",
            "data:image/jpeg;base64,   ", "data:image/jpeg,abc;base64,xyz")) {
            val result = UIMessagePart.Image(uri).encodeBase64(withPrefix = false)
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
