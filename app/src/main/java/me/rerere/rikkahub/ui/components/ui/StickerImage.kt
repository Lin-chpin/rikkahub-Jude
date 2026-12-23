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
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

private const val TAG = "StickerImage"
private val downloads = StickerDownloads()

private fun stickerCacheFile(context: Context, url: String): File {
    val dir = File(context.filesDir, "sticker_cache_v1")
    val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
    val key = digest.joinToString("") { "%02x".format(it) }
    return File(dir, "$key.bin")
}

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
    if (response.code != 200) throw IOException("Sticker HTTP ${response.code}")
    val body = response.body
    if (body.contentType()?.type == "text") throw IOException("Unexpected sticker response")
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
    val client = remember(base) {
        base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }
    var state by remember(url, retry) { mutableStateOf<StickerSource>(StickerSource.Loading) }
    LaunchedEffect(url, retry) {
        try {
            val file = withContext(Dispatchers.IO) {
                val target = stickerCacheFile(context, url)
                if (retry > 0 && target.exists()) {
                    target.delete()
                }
                if (!target.isFile || target.length() == 0L) {
                    downloads.fetch(url, { target.isFile && target.length() > 0L }) {
                        downloadSticker(url, target, client)
                    }
                }
                if (!target.isFile || target.length() == 0L) {
                    throw IOException("Sticker cache missing after download")
                }
                target
            }
            state = StickerSource.Ready(file)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Failed to load sticker: $url", error)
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
                    stickerCacheFile(context, url).delete()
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
