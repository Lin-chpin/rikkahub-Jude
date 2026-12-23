package me.rerere.rikkahub.data.files

import android.content.Context
import android.graphics.BitmapFactory
import me.rerere.rikkahub.data.images.normalizePhoto
import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import androidx.core.net.toUri
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.images.ChatPhotoAspectRatioCache
import me.rerere.rikkahub.data.images.shouldCacheChatPhotoMimeType
import me.rerere.rikkahub.data.repository.AssistantAlbumRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.exportImageFile
import me.rerere.rikkahub.utils.getActivity
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

data class RestoredFile(
    val relativePath: String,
    val displayName: String,
    val mimeType: String,
    val bytes: ByteArray,
)

class FilesManager(
    private val context: Context,
    private val repository: FilesRepository,
    private val appScope: AppScope,
    private val assistantAlbumRepository: AssistantAlbumRepository,
) {
    val appFilesDir: File
        get() = context.filesDir

    companion object {
        private const val TAG = "FilesManager"

        private fun imageReferenceDir(context: Context): File = context.noBackupFilesDir.resolve("image_references")

        private fun imageReferenceFile(context: Context, path: String): File? =
            File(path).canonicalFile.takeIf { it.parentFile == imageReferenceDir(context).canonicalFile }

        internal fun deleteImageReferenceFile(context: Context, path: String) {
            imageReferenceFile(context, path)?.delete()
        }
        private val REPLACEABLE_FOLDERS = setOf(
            FileFolders.UPLOAD,
            FileFolders.IMAGES,
            FileFolders.SKILLS,
            FileFolders.FONTS,
        )
    }

    suspend fun saveManagedFromUri(
        folder: String,
        uri: Uri,
        displayName: String? = null,
        mimeType: String? = null,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val resolvedName = displayName ?: getFileNameFromUri(uri) ?: "file"
        val resolvedMime = mimeType ?: getFileMimeType(uri) ?: "application/octet-stream"
        val target = createTargetFile(folder, resolvedName, resolvedMime)
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = resolvedName,
            mimeType = resolvedMime,
        )
    }

    suspend fun saveManagedFromBytes(
        folder: String,
        bytes: ByteArray,
        displayName: String,
        mimeType: String = "application/octet-stream",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeBytes(bytes)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    suspend fun saveManagedText(
        folder: String,
        text: String,
        displayName: String = "pasted_text.txt",
        mimeType: String = "text/plain",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeText(text)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    fun observe(folder: String = FileFolders.UPLOAD): Flow<List<ManagedFileEntity>> =
        repository.listByFolder(folder)

    fun observeChatUploads(): Flow<List<ManagedFileEntity>> =
        combine(observe(FileFolders.UPLOAD), assistantAlbumRepository.observeGeneratedImageUrls()) { uploads, urls ->
            val excluded = excludedGeneratedUploadPaths(uploads, generatedRelativePaths(urls))
            uploads.filterNot { it.relativePath in excluded }
        }.flowOn(Dispatchers.IO)

    suspend fun list(folder: String = FileFolders.UPLOAD): List<ManagedFileEntity> =
        repository.listByFolder(folder).first()

    suspend fun get(id: Long): ManagedFileEntity? = repository.getById(id)

    suspend fun getByRelativePath(relativePath: String): ManagedFileEntity? = repository.getByPath(relativePath)

    fun getFile(entity: ManagedFileEntity): File =
        File(context.filesDir, entity.relativePath)

    fun createChatFilesByContents(uris: List<Uri>): List<Uri> =
        createChatFilesByContents(uris) { file, displayName, mimeType ->
            trackManagedFile(FileFolders.UPLOAD, file, displayName, mimeType)
        }

    private fun createChatFilesByContents(
        uris: List<Uri>,
        normalizeImages: Boolean = false,
        onFileCopied: (File, String, String) -> Unit,
    ): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        uris.forEach { uri ->
            var copiedFile: File? = null
            var createdFile = false
            runCatching {
                val sourceName = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
                val sourceMime = getFileMimeType(uri)
                val fileName = buildUuidFileName(displayName = sourceName, mimeType = sourceMime)
                var file = dir.resolve(fileName).also { copiedFile = it }
                if (!file.exists()) {
                    createdFile = file.createNewFile()
                }
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: error("Failed to open input stream for $uri")
                inputStream.use { input ->
                    file.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                var guessedMime = sourceMime ?: guessMimeType(file, sourceName)
                var displayName = sourceName
                if (shouldCacheChatPhotoMimeType(guessedMime)) {
                    val normalized = if (normalizeImages) normalizePhoto(file) else file
                    if (normalized != file) {
                        copiedFile = normalized
                        file = normalized
                        guessedMime = "image/jpeg"
                        displayName = sourceName.substringBeforeLast('.') + ".jpg"
                    }
                    val localUri = file.toUri().toString()
                    // The synchronous import helper has callers on the UI thread, so bounds reads stay on IO.
                    appScope.launch(Dispatchers.IO) {
                        ChatPhotoAspectRatioCache.getOrRead(context, localUri)
                    }
                }
                onFileCopied(file, displayName, guessedMime)
                newUris.add(file.toUri())
            }.onFailure {
                if (createdFile) copiedFile?.delete()
                it.printStackTrace()
                Log.e(TAG, "createChatFilesByContents: Failed to save file from $uri", it)
                Logging.log(
                    TAG,
                    "createChatFilesByContents: Failed to save file from $uri ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
        return newUris
    }

    suspend fun createChatFilesByContentsOnIo(uris: List<Uri>): List<Uri> {
        val copiedRelativePaths = mutableListOf<String>()
        val trackingJobs = mutableListOf<Job>()
        return try {
            withContext(Dispatchers.IO) {
                createChatFilesByContents(uris, normalizeImages = true) { file, displayName, mimeType ->
                    copiedRelativePaths.add(buildRelativePath(FileFolders.UPLOAD, file))
                    trackingJobs.add(trackManagedFile(FileFolders.UPLOAD, file, displayName, mimeType))
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) {
                trackingJobs.joinAll()
                copiedRelativePaths.forEach { relativePath ->
                    runCatching {
                        File(context.filesDir, relativePath).delete()
                        repository.deleteByPath(relativePath)
                    }.onFailure { error ->
                        Log.e(TAG, "createChatFilesByContentsOnIo: Failed to clean cancelled import", error)
                    }
                }
            }
            throw cancelled
        }
    }

    fun createChatFilesByByteArrays(
        byteArrays: List<ByteArray>,
        displayName: String = "image.png",
        mimeType: String = "image/png",
    ): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        byteArrays.forEach { byteArray ->
            var file: File? = null
            try {
                if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                    error("Failed to create upload directory")
                }
                file = dir.resolve(buildUuidFileName(displayName = displayName, mimeType = mimeType))
                file.createNewFile()
                file.outputStream().use { outputStream ->
                    outputStream.write(byteArray)
                }
                trackManagedFile(
                    folder = FileFolders.UPLOAD,
                    file = file,
                    displayName = displayName,
                    mimeType = mimeType
                )
                newUris.add(file.toUri())
            } catch (error: Exception) {
                file?.takeIf { it.exists() }?.delete()
                Log.e(TAG, "createChatFilesByByteArrays: Failed to save image", error)
                Logging.log(
                    TAG,
                    "createChatFilesByByteArrays: Failed to save image ${error::class.simpleName ?: "Exception"}"
                )
            }
        }
        return newUris
    }

    internal suspend fun createGeneratedImageFilesByByteArrays(
        byteArrays: List<ByteArray>,
        displayName: String = "generated_image.png",
        mimeType: String = "image/png",
    ): List<Uri> {
        val files = mutableListOf<File>()
        try {
            return withContext(Dispatchers.IO) {
                byteArrays.forEach { bytes ->
                    val file = createTargetFile(FileFolders.IMAGES, displayName, mimeType)
                    files.add(file)
                    file.writeBytes(bytes)
                    createManagedFileEntity(FileFolders.IMAGES, file, displayName, mimeType)
                }
                files.map(File::toUri)
            }
        } catch (error: Exception) {
            withContext(NonCancellable + Dispatchers.IO) {
                files.forEach { file ->
                    file.delete()
                    repository.deleteByPath(buildRelativePath(FileFolders.IMAGES, file))
                }
            }
            throw error
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun convertBase64ImagePartToLocalFile(message: UIMessage): UIMessage =
        withContext(Dispatchers.IO) {
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Image -> {
                            if (part.url.startsWith("data:image")) {
                                val sourceByteArray = Base64.decode(part.url.substringAfter("base64,").toByteArray())
                                val bitmap = BitmapFactory.decodeByteArray(sourceByteArray, 0, sourceByteArray.size)
                                val byteArray = FileUtils.compressBitmapToPng(bitmap)
                                val urls = if (message.role == MessageRole.ASSISTANT) {
                                    createGeneratedImageFilesByByteArrays(listOf(byteArray))
                                } else {
                                    createChatFilesByByteArrays(listOf(byteArray))
                                }
                                Log.i(
                                    TAG,
                                    "convertBase64ImagePartToLocalFile: convert base64 img to ${urls.joinToString(", ")}"
                                )
                                part.copy(
                                    url = urls.first().toString(),
                                )
                            } else {
                                part
                            }
                        }

                        else -> part
                    }
                }
            )
        }

    fun deleteChatFiles(uris: List<Uri>) {
        val relativePaths = mutableSetOf<String>()
        uris.filter { it.toString().startsWith("file:") }.forEach { uri ->
            val file = uri.toFile()
            val relativePath = getRelativePathInFilesDir(file) ?: return@forEach
            relativePaths.add(relativePath)
            if (file.exists()) {
                file.delete()
            }
        }
        if (relativePaths.isNotEmpty()) {
            appScope.launch(Dispatchers.IO) {
                relativePaths.forEach { path ->
                    repository.deleteByPath(path)
                }
            }
        }
    }

    internal suspend fun deleteUnreferencedAlbumFile(imageUrl: String) = withContext(Dispatchers.IO) {
        val file = albumLocalFile(imageUrl) ?: return@withContext
        val relativePath = getRelativePathInFilesDir(file) ?: return@withContext
        if (relativePath.substringBefore('/') !in setOf(FileFolders.UPLOAD, FileFolders.IMAGES)) return@withContext
        if (!file.exists() || file.delete()) {
            repository.deleteByPath(relativePath)
        }
    }

    suspend fun countChatFiles(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            return@withContext Pair(0, 0)
        }
        val excluded = excludedGeneratedUploadPaths(
            uploads = list(FileFolders.UPLOAD),
            albumRelativePaths = generatedRelativePaths(assistantAlbumRepository.generatedImageUrls()),
        )
        val files = dir.listFiles().orEmpty().filter { file ->
            file.isFile && buildRelativePath(FileFolders.UPLOAD, file) !in excluded
        }
        Pair(files.size, files.sumOf(File::length))
    }

    private fun generatedRelativePaths(urls: Set<String>): Set<String> = urls.mapNotNullTo(mutableSetOf()) { url ->
        albumLocalFile(url)?.let(::getRelativePathInFilesDir)
    }

    private fun albumLocalFile(url: String): File? {
        val uri = url.toUri()
        return when {
            uri.scheme == "file" -> uri.path?.let(::File)
            uri.scheme == null && url.startsWith('/') -> File(url)
            else -> null
        }
    }

    fun createChatTextFile(text: String): UIMessagePart.Document {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val fileName = buildUuidFileName(displayName = "pasted_text.txt", mimeType = "text/plain")
        val file = dir.resolve(fileName)
        file.writeText(text)
        trackManagedFile(
            folder = FileFolders.UPLOAD,
            file = file,
            displayName = "pasted_text.txt",
            mimeType = "text/plain"
        )
        return UIMessagePart.Document(
            url = file.toUri().toString(),
            fileName = "pasted_text.txt",
            mime = "text/plain"
        )
    }

    fun resolveLocalAlbumImageUri(imageUrl: String): Uri? = when (val source = resolveLocalAlbumImageSource(imageUrl)) {
        is LocalAlbumImageSource.LocalFile -> source.file.toUri()
        is LocalAlbumImageSource.Content -> {
            val uri = Uri.parse(source.uri)
            try {
                context.contentResolver.openInputStream(uri)?.use { uri }
            } catch (_: java.io.IOException) {
                null
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        null -> null
    }

    internal suspend fun copyImageReference(uri: Uri): String = withContext(Dispatchers.IO) {
        val extension = imageReferenceCopyExtension(
            mimeType = context.contentResolver.getType(uri),
            localPath = uri.path.takeIf { uri.scheme.equals("file", ignoreCase = true) },
        )
        writeImageReferenceCopy(imageReferenceDir(context), extension) { target ->
            val source = checkNotNull(context.contentResolver.openInputStream(uri))
            source.use { input ->
                target.outputStream().use { output ->
                    check(input.copyTo(output) > 0)
                }
            }
            normalizePhoto(target, forceJpeg = extension == null)
        }.absolutePath
    }

    internal fun findImageReferencePath(path: String): String? =
        imageReferenceFile(context, path)?.takeIf(File::isFile)?.absolutePath

    internal suspend fun deleteImageReference(path: String) = withContext(Dispatchers.IO) {
        deleteImageReferenceFile(context, path)
    }

    fun getImagesDir(): File {
        val dir = context.filesDir.resolve("images")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun createImageFileFromBase64(base64Data: String, filePath: String): File {
        val data = if (base64Data.startsWith("data:image")) {
            base64Data.substringAfter("base64,")
        } else {
            base64Data
        }

        val byteArray = Base64.decode(data.toByteArray())
        val file = File(filePath)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArray)
        return file
    }

    fun listImageFiles(): List<File> {
        val imagesDir = getImagesDir()
        return imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("png", "jpg", "jpeg", "webp") }
            ?.toList()
            ?: emptyList()
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun saveMessageImage(activityContext: Context, image: String) = withContext(Dispatchers.IO) {
        try {
            val activity = requireNotNull(activityContext.getActivity()) { "Could not save image" }
            when {
                image.startsWith("data:image") -> {
                    val byteArray = Base64.decode(image.substringAfter("base64,").toByteArray())
                    val bitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                        ?: error("Could not save image")
                    check(activityContext.exportImage(activity, bitmap)) { "Could not save image" }
                }

                image.startsWith("file:") -> {
                    val file = image.toUri().toFile()
                    check(activityContext.exportImageFile(activity, file)) { "Could not save image" }
                }

                image.startsWith("/") -> {
                    check(activityContext.exportImageFile(activity, File(image))) { "Could not save image" }
                }

                image.startsWith("http") -> {
                    val connection = URL(image).openConnection() as HttpURLConnection
                    try {
                        connection.connect()
                        check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                            "Could not save image"
                        }
                        val bitmap = connection.inputStream.use { BitmapFactory.decodeStream(it) }
                            ?: error("Could not save image")
                        check(activityContext.exportImage(activity, bitmap)) { "Could not save image" }
                    } finally {
                        connection.disconnect()
                    }
                }

                else -> error("Could not save image")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "saveMessageImage failed", error)
            throw IllegalStateException("Could not save image", error)
        }
    }

    suspend fun syncFolder(folder: String = FileFolders.UPLOAD): Int = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        if (!dir.exists()) return@withContext 0
        val files = dir.listFiles()?.filter { it.isFile } ?: return@withContext 0
        var inserted = 0
        files.forEach { file ->
            val relativePath = "${folder}/${file.name}"
            val existing = repository.getByPath(relativePath)
            if (existing == null) {
                val now = System.currentTimeMillis()
                val displayName = file.name
                val mimeType = guessMimeType(file, displayName)
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = file.lastModified().takeIf { it > 0 } ?: now,
                        updatedAt = now,
                    )
                )
                inserted += 1
            }
        }
        inserted
    }

    suspend fun replaceManagedFiles(files: List<RestoredFile>): Map<String, String> =
        withContext(Dispatchers.IO) {
            val distinctFiles = files
                .distinctBy { normalizeRestoredPath(it.relativePath) }
            val prepared = distinctFiles
                .map { file ->
                    val relativePath = normalizeRestoredPath(file.relativePath)
                    val target = restoredFileTarget(relativePath)
                    relativePath to target
                }

            REPLACEABLE_FOLDERS.forEach { folder ->
                File(context.filesDir, folder).deleteRecursively()
                File(context.filesDir, folder).mkdirs()
                repository.deleteByFolder(folder)
            }

            val restoredUris = linkedMapOf<String, String>()
            distinctFiles
                .forEachIndexed { index, file ->
                    val relativePath = prepared[index].first
                    val target = prepared[index].second
                    target.parentFile?.mkdirs()
                    target.writeBytes(file.bytes)
                    val now = System.currentTimeMillis()
                    repository.insert(
                        ManagedFileEntity(
                            folder = relativePath.substringBefore('/'),
                            relativePath = relativePath,
                            displayName = file.displayName.ifBlank {
                                relativePath.substringAfterLast('/')
                            },
                            mimeType = file.mimeType.ifBlank { "application/octet-stream" },
                            sizeBytes = target.length(),
                            createdAt = now,
                            updatedAt = now,
                        )
                    )
                    restoredUris[relativePath] = target.toUri().toString()
                }
            restoredUris
        }

    suspend fun delete(id: Long, deleteFromDisk: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val entity = repository.getById(id) ?: return@withContext false
        if (deleteFromDisk) {
            runCatching { getFile(entity).delete() }
        }
        repository.deleteById(id) > 0
    }

    private fun createTargetFile(folder: String, displayName: String, mimeType: String?): File {
        val dir = File(context.filesDir, folder)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FileUtils.buildUuidFileName(displayName = displayName, mimeType = mimeType))
    }

    private fun buildUuidFileName(displayName: String?, mimeType: String?): String =
        FileUtils.buildUuidFileName(displayName, mimeType)

    private suspend fun createManagedFileEntity(
        folder: String,
        file: File,
        displayName: String,
        mimeType: String,
    ): ManagedFileEntity {
        val now = System.currentTimeMillis()
        return repository.insert(
            ManagedFileEntity(
                folder = folder,
                relativePath = buildRelativePath(folder, file),
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    private fun trackManagedFile(folder: String, file: File, displayName: String, mimeType: String): Job {
        val relativePath = buildRelativePath(folder, file)
        return appScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = repository.getByPath(relativePath)
                if (existing != null) {
                    return@runCatching
                }
                val now = System.currentTimeMillis()
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }.onFailure {
                Log.e(TAG, "trackManagedFile: Failed to track file ${file.absolutePath}", it)
                Logging.log(
                    TAG,
                    "trackManagedFile: Failed to track file ${file.absolutePath} ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
    }

    private fun buildRelativePath(folder: String, file: File): String =
        FileUtils.buildRelativePath(folder, file)

    private fun normalizeRestoredPath(path: String): String {
        val normalized = path.replace('\\', '/').trim('/')
        require(normalized.isNotBlank()) { "恢复文件路径为空" }
        require(normalized.split('/').none { it.isBlank() || it == "." || it == ".." }) {
            "恢复文件路径无效：$path"
        }
        require(normalized.substringBefore('/') in REPLACEABLE_FOLDERS) {
            "恢复文件目录不受支持：$path"
        }
        return normalized
    }

    private fun restoredFileTarget(relativePath: String): File {
        val root = context.filesDir.canonicalFile
        val target = File(root, relativePath).canonicalFile
        require(target.path.startsWith(root.path + File.separator)) {
            "恢复文件路径越界：$relativePath"
        }
        return target
    }

    private fun getRelativePathInFilesDir(file: File): String? =
        FileUtils.getRelativePathInFilesDir(context.filesDir, file)

    fun getFileNameFromUri(uri: Uri): String? =
        FileUtils.getFileNameFromUri(context, uri)

    fun getFileMimeType(uri: Uri): String? =
        FileUtils.getFileMimeType(context, uri)

    private fun guessMimeType(file: File, fileName: String): String =
        FileUtils.guessMimeType(file, fileName)
}

object FileFolders {
    const val UPLOAD = "upload"
    const val IMAGES = "images"
    const val SKILLS = "skills"
    const val FONTS = "fonts"
}

suspend fun FilesManager.saveUploadFromUri(
    uri: Uri,
    displayName: String? = null,
    mimeType: String? = null,
): ManagedFileEntity = saveManagedFromUri(
    folder = FileFolders.UPLOAD,
    uri = uri,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadFromBytes(
    bytes: ByteArray,
    displayName: String,
    mimeType: String = "application/octet-stream",
): ManagedFileEntity = saveManagedFromBytes(
    folder = FileFolders.UPLOAD,
    bytes = bytes,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadText(
    text: String,
    displayName: String = "pasted_text.txt",
    mimeType: String = "text/plain",
): ManagedFileEntity = saveManagedText(
    folder = FileFolders.UPLOAD,
    text = text,
    displayName = displayName,
    mimeType = mimeType,
)
