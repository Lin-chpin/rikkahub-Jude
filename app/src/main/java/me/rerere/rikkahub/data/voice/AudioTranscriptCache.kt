package me.rerere.rikkahub.data.voice

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.supportsAudioInput
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.BatchFileTranscriber
import me.rerere.common.cache.Base64JsonKeyCodec
import me.rerere.common.cache.CacheEntry
import me.rerere.common.cache.PerKeyFileCacheStore
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.model.Assistant
import okhttp3.OkHttpClient
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class AudioTranscriptRecord(
    val text: String,
    val source: String,
)

sealed interface AudioTranscriptState {
    data object Idle : AudioTranscriptState
    data object WaitingForAi : AudioTranscriptState
    data object Pending : AudioTranscriptState
    data class Ready(val text: String, val source: String = "") : AudioTranscriptState
    data class Failed(val reason: String) : AudioTranscriptState
}

/**
 * Persists audio transcripts keyed by file SHA-256 under filesDir/audio_transcripts_v1.
 * Background transcription runs immediately after sending, prioritizing configured ASR first
 * and falling back to an audio-capable model (compression model, then chat model).
 */
object AudioTranscriptCache {
    private const val TAG = "AudioTranscriptCache"
    private const val CACHE_DIR_NAME = "audio_transcripts_v1"

    private val _states = MutableStateFlow<Map<String, AudioTranscriptState>>(emptyMap())
    val states: StateFlow<Map<String, AudioTranscriptState>> = _states.asStateFlow()

    private val memoryCache = ConcurrentHashMap<String, AudioTranscriptRecord>()
    private val awaitingInline = ConcurrentHashMap.newKeySet<String>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val uriToHash = ConcurrentHashMap<String, String>()

    @Volatile
    private var store: PerKeyFileCacheStore<String, AudioTranscriptRecord>? = null

    private fun getStore(context: Context): PerKeyFileCacheStore<String, AudioTranscriptRecord> {
        return store ?: synchronized(this) {
            store ?: PerKeyFileCacheStore(
                dir = context.applicationContext.filesDir.resolve(CACHE_DIR_NAME),
                keyCodec = Base64JsonKeyCodec(serializer<String>()),
                valueSerializer = AudioTranscriptRecord.serializer(),
            ).also { store = it }
        }
    }

    private fun resolveFile(uriString: String): File? {
        if (!uriString.startsWith("file://")) return null
        val path = uriString.toUri().path ?: return null
        return File(path).takeIf { it.isFile && it.length() > 0L }
    }

    private fun sha256(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    fun getTranscriptSync(context: Context?, uriString: String): String? {
        memoryCache[uriString]?.let { return it.text }
        val file = resolveFile(uriString) ?: return null
        val hash = uriToHash[uriString] ?: sha256(file)?.also { uriToHash[uriString] = it } ?: return null
        memoryCache[hash]?.let {
            memoryCache[uriString] = it
            return it.text
        }
        val ctx = context ?: return null
        val loaded = runCatching { getStore(ctx).loadEntry(hash)?.value }.getOrNull()
            ?.takeIf { it.text.isNotBlank() } ?: return null
        memoryCache[hash] = loaded
        memoryCache[uriString] = loaded
        _states.update { it + (uriString to AudioTranscriptState.Ready(loaded.text, loaded.source)) }
        return loaded.text
    }

    fun getState(uriString: String): AudioTranscriptState =
        _states.value[uriString] ?: memoryCache[uriString]?.let { AudioTranscriptState.Ready(it.text, it.source) }
            ?: AudioTranscriptState.Idle

    fun preload(context: Context, uriString: String) {
        if (getState(uriString) !is AudioTranscriptState.Idle) return
        getTranscriptSync(context, uriString)
    }

    fun markWaitingForAi(uriString: String) {
        if (getState(uriString) is AudioTranscriptState.Ready) return
        awaitingInline.add(uriString)
        _states.update { it + (uriString to AudioTranscriptState.WaitingForAi) }
    }

    fun clearWaitingForAi(uriString: String) {
        awaitingInline.remove(uriString)
        _states.update { current ->
            if (current[uriString] is AudioTranscriptState.WaitingForAi) {
                val cached = memoryCache[uriString]
                val next = cached?.let { AudioTranscriptState.Ready(it.text, it.source) } ?: AudioTranscriptState.Idle
                current + (uriString to next)
            } else {
                current
            }
        }
    }

    fun putDirect(context: Context, uriString: String, text: String, source: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        awaitingInline.remove(uriString)
        val record = AudioTranscriptRecord(cleaned, source)
        val file = resolveFile(uriString)
        val hash = file?.let { uriToHash[uriString] ?: sha256(it)?.also { h -> uriToHash[uriString] = h } }
        if (hash != null) {
            save(context, hash, uriString, record.text, record.source)
        } else {
            memoryCache[uriString] = record
        }
        _states.update { it + (uriString to AudioTranscriptState.Ready(record.text, record.source)) }
    }

    fun enqueue(
        context: Context,
        uriString: String,
        settings: Settings,
        assistant: Assistant?,
        providers: ProviderManager,
        httpClient: OkHttpClient,
        appScope: CoroutineScope,
    ) {
        if (getTranscriptSync(context, uriString) != null) return
        if (uriString in awaitingInline) return
        if (!inFlight.add(uriString)) return
        _states.update { it + (uriString to AudioTranscriptState.Pending) }
        val appCtx = context.applicationContext
        appScope.launch(Dispatchers.IO) {
            try {
                val result = transcribeNow(appCtx, uriString, settings, assistant, providers, httpClient)
                if (result != null) {
                    _states.update { it + (uriString to AudioTranscriptState.Ready(result.text, result.source)) }
                } else {
                    _states.update { it + (uriString to AudioTranscriptState.Failed("未配置可用转写服务或识别失败")) }
                }
            } catch (cancelled: CancellationException) {
                _states.update { it + (uriString to AudioTranscriptState.Idle) }
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "Background transcript failed cause=${error::class.simpleName}")
                _states.update { it + (uriString to AudioTranscriptState.Failed("转写失败，点击重试")) }
            } finally {
                inFlight.remove(uriString)
            }
        }
    }

    /**
     * Used only when a pure-text model must consume a voice message that has no cached transcript yet.
     */
    suspend fun transcribeWithTimeout(
        context: Context,
        uriString: String,
        settings: Settings,
        assistant: Assistant?,
        providers: ProviderManager,
        httpClient: OkHttpClient,
        timeoutMs: Long = 6_000L,
        asrOnly: Boolean = false,
    ): String? {
        getTranscriptSync(context, uriString)?.let { return it }
        if (asrOnly) _states.update { it + (uriString to AudioTranscriptState.Pending) }
        val result = try {
            withTimeoutOrNull(timeoutMs) {
                transcribeNow(context.applicationContext, uriString, settings, assistant, providers, httpClient, asrOnly)
            }
        } catch (cancelled: CancellationException) {
            if (asrOnly) _states.update { it + (uriString to AudioTranscriptState.Idle) }
            throw cancelled
        } catch (error: Exception) {
            if (!asrOnly) throw error
            Log.w(TAG, "ASR fallback failed cause=${error::class.simpleName}")
            null
        }
        if (asrOnly) {
            val state = result?.let { AudioTranscriptState.Ready(it.text, it.source) }
                ?: AudioTranscriptState.Failed("未配置可用转写服务或识别失败")
            _states.update { it + (uriString to state) }
        }
        return result?.text
    }

    private suspend fun transcribeNow(
        context: Context,
        uriString: String,
        settings: Settings,
        assistant: Assistant?,
        providers: ProviderManager,
        httpClient: OkHttpClient,
        asrOnly: Boolean = false,
    ): AudioTranscriptRecord? = withContext(Dispatchers.IO) {
        val file = resolveFile(uriString) ?: return@withContext null
        val hash = uriToHash[uriString] ?: sha256(file)?.also { uriToHash[uriString] = it } ?: return@withContext null
        memoryCache[hash]?.let {
            memoryCache[uriString] = it
            return@withContext it
        }
        getStore(context).loadEntry(hash)?.value?.takeIf { it.text.isNotBlank() }?.let {
            memoryCache[hash] = it
            memoryCache[uriString] = it
            return@withContext it
        }

        // Priority 1: User's configured ASR provider.
        val asrProvider = settings.getSelectedASRProvider()
        if (asrProvider != null) {
            val asrText = BatchFileTranscriber.transcribe(file, asrProvider, httpClient).getOrNull()
                ?.trim()?.takeIf(String::isNotBlank)
            if (asrText != null) {
                val src = "asr:${asrProvider::class.simpleName}"
                save(context, hash, uriString, asrText, src)
                return@withContext AudioTranscriptRecord(asrText, src)
            }
        }

        // The rejected model is still present in this request's settings snapshot.
        if (asrOnly) return@withContext null

        // Priority 2: Audio-capable model fallback (compression model first, then chat model).
        val fallbackTarget = resolveFallbackAudioModel(settings, assistant) ?: return@withContext null
        val (model, providerSetting) = fallbackTarget
        val provider = providers.getProviderByType(providerSetting)
        val prompt = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Audio(url = Uri.fromFile(file).toString()),
                UIMessagePart.Text(
                    "请把这段语音准确转写为纯文本：固定包含两行：\n听感：（写出你真实听到的说话语气、情绪、语速、停顿，以及笑声、叹气、哼唱、水声、键盘声等明显动作或背景音；没听到的声音绝不编造）\n原话：（用户说出口的原话逐字转写）\n只输出这两行，不要回复或解释。"
                ),
            ),
        )
        val text = runCatching {
            provider.generateText(
                providerSetting = providerSetting,
                messages = listOf(prompt),
                params = TextGenerationParams(
                    model = model.copy(tools = emptySet()),
                    suppressContentLogs = true,
                ),
            ).choices.firstOrNull()?.message?.toText().orEmpty().trim()
        }.onFailure { error ->
            Log.w(TAG, "Fallback audio model transcript failed cause=${error::class.simpleName}")
        }.getOrNull()?.takeIf(String::isNotBlank) ?: return@withContext null

        val src = "model:${model.modelId}"
        save(context, hash, uriString, text, src)
        AudioTranscriptRecord(text, src)
    }

    private fun save(context: Context, hash: String, uriString: String, text: String, source: String) {
        val record = AudioTranscriptRecord(text, source)
        memoryCache[hash] = record
        memoryCache[uriString] = record
        runCatching {
            getStore(context).saveEntry(hash, CacheEntry(record))
        }.onFailure { error ->
            Log.w(TAG, "Failed to persist transcript cache cause=${error::class.simpleName}")
        }
    }

    private fun resolveFallbackAudioModel(
        settings: Settings,
        assistant: Assistant?,
    ): Pair<Model, ProviderSetting>? {
        val candidates = buildList {
            settings.compressModelId?.let { settings.findModelById(it) }?.let(::add)
            val activeAssistant = assistant ?: settings.assistants.firstOrNull { it.id == settings.assistantId }
            settings.findModelById(activeAssistant?.chatModelId ?: settings.chatModelId)?.let(::add)
        }
        for (model in candidates) {
            if (!model.supportsAudioInput()) continue
            val provider = model.findProvider(settings.providers) ?: continue
            val supported = provider is ProviderSetting.Google ||
                (provider is ProviderSetting.OpenAI && !provider.useResponseApi)
            if (supported) return model to provider
        }
        return null
    }
}
