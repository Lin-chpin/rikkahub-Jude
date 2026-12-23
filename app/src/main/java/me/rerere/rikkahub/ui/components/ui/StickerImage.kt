package me.rerere.rikkahub.ui.components.ui

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.rerere.common.http.suppressContentLogs
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.koin.compose.koinInject
import java.io.File
import java.io.IOException
import kotlin.coroutines.resumeWithException

private const val TAG = "StickerImage"

internal suspend fun downloadSticker(url: String, target: File, client: OkHttpClient) {
    val dir = target.parentFile ?: throw IOException("Missing sticker cache dir")
    if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
        throw IOException("Failed to create sticker cache dir")
    }
    val request = Request.Builder().url(url).suppressContentLogs(true).build()
    val call = client.newCall(request)
    suspendCancellableCoroutine<Unit> { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                // Keep the cancellation handler active until OkHttp has finished reading the body.
                val result = runCatching {
                    response.use {
                        cont.context.ensureActive()
                        saveStickerResponse(it, dir, target) { cont.context.ensureActive() }
                    }
                }
                cont.resumeWith(result)
            }
        })
    }
}

private fun saveStickerResponse(response: Response, dir: File, target: File, ensureActive: () -> Unit) {
    if (response.code != 200) {
        val message = "Sticker HTTP ${response.code}"
        if (response.code !in 500..599) throw PermanentStickerDownloadException(message)
        throw IOException(message)
    }
    val body = response.body
    if (body.contentType()?.type == "text") throw PermanentStickerDownloadException("Unexpected sticker response")
    val expectedLength = body.contentLength()
    val temp = File.createTempFile("sticker_", ".tmp", dir)
    try {
        var length = 0L
        val buffer = ByteArray(16 * 1024)
        body.byteStream().use { input ->
            temp.outputStream().use { output ->
                while (true) {
                    ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    length += read
                }
            }
        }
        if (length == 0L || (expectedLength >= 0L && expectedLength != length)) {
            throw IOException("Incomplete sticker")
        }
        ensureActive()
        if (!temp.renameTo(target)) throw IOException("Failed to publish sticker cache file")
    } finally {
        temp.delete()
    }
}


private sealed interface StickerSource {
    data object Loading : StickerSource
    data object Failed : StickerSource
    data class Ready(val file: File) : StickerSource
}

@Composable
private fun rememberStickerSource(url: String, retry: Int): StickerSource {
    val context = LocalContext.current.applicationContext
    val base = koinInject<OkHttpClient>()
    val client = remember(base) { stickerHttpClient(base) }
    val disk = remember(context) { StickerDiskCache(context.filesDir, context.cacheDir) }
    var state by remember(url, retry, disk) {
        val ready = if (retry == 0) disk.find(url) else null
        mutableStateOf<StickerSource>(ready?.let { StickerSource.Ready(it) } ?: StickerSource.Loading)
    }
    if (state == StickerSource.Loading) LaunchedEffect(url, retry, disk, client) {
        try {
            state = StickerSource.Ready(withContext(Dispatchers.IO) {
                loadSticker(disk, url, client, force = retry > 0)
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Failed to load sticker", error)
            state = StickerSource.Failed
        }
    }
    return state
}

@Composable
internal fun StickerImage(
    url: String,
    description: String?,
    modifier: Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    retry: Int = 0,
    showFailureIcon: Boolean = true,
    onLoaded: (Boolean) -> Unit = {},
) {
    val callback by rememberUpdatedState(onLoaded)
    var invalid by remember(url, retry) { mutableStateOf(false) }
    val source = if (invalid) StickerSource.Failed else rememberStickerSource(url, retry)
    when (source) {
        is StickerSource.Ready -> AsyncImage(
            model = source.file,
            contentDescription = description,
            modifier = modifier,
            contentScale = contentScale,
            onSuccess = { callback(true) },
            onError = { invalid = true },
        )
        StickerSource.Loading -> Box(modifier, contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        }
        StickerSource.Failed -> {
            val context = LocalContext.current.applicationContext
            LaunchedEffect(url, retry, invalid) {
                callback(false)
                if (invalid) withContext(Dispatchers.IO) {
                    StickerDiskCache(context.filesDir, context.cacheDir).delete(url)
                }
            }
            Box(modifier, contentAlignment = Alignment.Center) {
                if (showFailureIcon) Icon(painterResource(android.R.drawable.ic_menu_report_image), description)
            }
        }
    }
}

@Composable
internal fun StickerPreview(url: String, onDismiss: () -> Unit) {
    when (val source = rememberStickerSource(url, 0)) {
        is StickerSource.Ready -> ImagePreviewDialog(listOf(source.file.absolutePath), onDismissRequest = onDismiss)
        StickerSource.Loading -> Dialog(onDismissRequest = onDismiss) { CircularProgressIndicator() }
        StickerSource.Failed -> Dialog(onDismissRequest = onDismiss) {
            Icon(painterResource(android.R.drawable.ic_menu_report_image), null)
        }
    }
}
