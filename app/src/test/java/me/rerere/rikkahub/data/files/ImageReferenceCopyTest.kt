package me.rerere.rikkahub.data.files

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageReferenceCopyTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun missingFileMimePreservesPngWebpAndJpegWithoutTranscoding() {
        assertEquals("png", imageReferenceCopyExtension(null, "/images/photo.PNG"))
        assertEquals("webp", imageReferenceCopyExtension(null, "/images/photo.webp"))
        assertEquals("jpg", imageReferenceCopyExtension("", "/images/photo.JPEG"))
        assertEquals("png", imageReferenceCopyExtension("image/png", null))
        assertEquals("jpg", imageReferenceCopyExtension("image/jpeg", "/images/wrong.png"))
        assertNull(imageReferenceCopyExtension(null, null))
        assertNull(imageReferenceCopyExtension(null, "/images/photo.gif"))
        assertNull(imageReferenceCopyExtension("image/gif", "/images/photo.png"))
    }

    @Test
    fun separateConsumersOwnUniqueCopiesAndDeletingEitherCopyOrSourceDoesNotAffectTheOthers() {
        val bytes = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val source = directory.newFile("album.png").apply { writeBytes(bytes) }
        val copies = directory.newFolder("references")
        val first = writeImageReferenceCopy(copies, "png") { source.copyTo(it, overwrite = true) }
        val second = writeImageReferenceCopy(copies, "png") { source.copyTo(it, overwrite = true) }
        assertNotEquals(source.absolutePath, first.absolutePath)
        assertNotEquals(first.absolutePath, second.absolutePath)
        assertArrayEquals(bytes, first.readBytes())
        assertTrue(first.delete())
        assertArrayEquals(bytes, source.readBytes())
        assertArrayEquals(bytes, second.readBytes())
        assertTrue(source.delete())
        assertArrayEquals(bytes, second.readBytes())
    }

    @Test
    fun failedWritesCleanOnlyTheirNewDestination() {
        val source = directory.newFile("album.webp").apply { writeBytes(byteArrayOf(1, 2)) }
        val copies = directory.newFolder("references")
        val retained = writeImageReferenceCopy(copies, "webp") { source.copyTo(it, overwrite = true) }
        val failure = java.io.IOException("write failed")
        val actual = runCatching {
            writeImageReferenceCopy(copies, "webp") {
                it.writeBytes(byteArrayOf(3))
                throw failure
            }
        }.exceptionOrNull()
        assertSame(failure, actual)
        assertTrue(source.isFile)
        assertEquals(listOf(retained.name), copies.listFiles()!!.map { it.name })
    }
}
