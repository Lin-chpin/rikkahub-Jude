package me.rerere.rikkahub.data.files

import android.content.Context
import android.content.ContextWrapper
import androidx.core.net.toFile
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.AssistantAlbumRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class GeneratedImageFilesTest {
    @Test
    fun generatedFilesAreTrackedSeparatelyAndCanBeReclaimed() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val isolated = Files.createTempDirectory(app.cacheDir.toPath(), "generated-image-test-").toFile()
        val context = object : ContextWrapper(app) {
            override fun getFilesDir(): File = isolated
        }
        val database = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val scope = AppScope()
        try {
            val manager = FilesManager(
                context,
                FilesRepository(database.managedFileDao()),
                scope,
                AssistantAlbumRepository(database.messageNodeDao()),
            )
            manager.saveManagedFromBytes(FileFolders.UPLOAD, byteArrayOf(1), "generated_image.png", "image/png")
            val regular = manager.saveManagedFromBytes(
                FileFolders.UPLOAD, byteArrayOf(2, 3), "camera.png", "image/png",
            )
            val generated = manager.createGeneratedImageFilesByByteArrays(listOf(byteArrayOf(4, 5, 6))).single()
            val local = generated.toFile()
            val tracked = manager.list(FileFolders.IMAGES).single()

            assertEquals(File(isolated, FileFolders.IMAGES), local.parentFile)
            assertTrue(local.isFile)
            assertEquals(3L, tracked.sizeBytes)
            assertEquals(1 to 2L, manager.countChatFiles())
            assertEquals(listOf(regular.id), manager.observeChatUploads().first().map { it.id })

            manager.deleteUnreferencedAlbumFile(generated.toString())

            assertFalse(local.exists())
            assertNull(manager.get(tracked.id))
            assertTrue(manager.getFile(regular).isFile)
        } finally {
            scope.cancel()
            database.close()
            isolated.deleteRecursively()
        }
    }
}
