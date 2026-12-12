package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalAlbumImageSourceTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun resolvesAbsolutePathsAndPercentEncodedFileUrisToTheSameReadableFile() {
        val image = directory.newFile("photo with spaces.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertEquals(LocalAlbumImageSource.LocalFile(image), resolveLocalAlbumImageSource(image.absolutePath))
        assertEquals(LocalAlbumImageSource.LocalFile(image), resolveLocalAlbumImageSource(image.toURI().toASCIIString()))
    }

    @Test
    fun missingFilesDirectoriesAndRelativePathsAreNotSelectable() {
        assertNull(resolveLocalAlbumImageSource(directory.root.resolve("missing.png").absolutePath))
        assertNull(resolveLocalAlbumImageSource(directory.root.toURI().toASCIIString()))
        assertNull(resolveLocalAlbumImageSource("photo.png"))
        assertNull(resolveLocalAlbumImageSource(""))
        assertNull(resolveLocalAlbumImageSource("file://remote-server/share/photo.png"))
    }

    @Test
    fun contentUrisRemainSourcesForResolverReadabilityChecksWhileNetworkAndInlineImagesAreRejected() {
        val content = "content://media/external/images/42"
        assertEquals(LocalAlbumImageSource.Content(content), resolveLocalAlbumImageSource(content))
        assertNull(resolveLocalAlbumImageSource("content:/images/42"))
        assertNull(resolveLocalAlbumImageSource("https://example.com/image.png"))
        assertNull(resolveLocalAlbumImageSource("data:image/png;base64,AAAA"))
        assertNull(resolveLocalAlbumImageSource("file:///photo.png?download=true"))
    }
}
