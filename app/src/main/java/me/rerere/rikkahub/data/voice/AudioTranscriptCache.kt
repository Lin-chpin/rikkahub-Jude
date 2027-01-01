package me.rerere.rikkahub.data.voice

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.Assistant
import okhttp3.OkHttpClient
import java.io.File
import java.net.URI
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
 * Current recordings may use a fallback model. Automatic history backfill only uses configured ASR.
 */
object AudioTranscriptCache {
    private const val TAG = "AudioTranscriptCache"
    private const val CACHE_DIR_NAME = "audio_transcripts_v1"

    private val _states = MutableStateFlow<Map<String, AudioTranscriptState>>(emptyMap())
    val states: StateFlow<Map<String, AudioTranscriptState>> = _states.asStateFlow()

    private val memoryCache = ConcurrentHashMap<String, AudioTranscriptRecord>()
    private val awaitingInline = ConcurrentHashMap.newKeySet<String>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<AudioTranscriptRecord?>>()
    private val historySlots = Semaphore(2)
    private val uriToHash = ConcurrentHashMap<String, String>()

    @Volatile
    private var store: PerKeyFileCacheStore<String, AudioTranscriptRecord>? = null

    private fun getStore(context: Context): PerKeyFileCacheStore<String, AudioTranscriptRecord> {
        return store ?: synchronized(this) {
            store ?: transcriptStore(context.applicationContext.filesDir).also { store = it }
        }
    }

    internal fun transcriptStore(filesDir: File) = PerKeyFileCacheStore(
        dir = filesDir.resolve(CACHE_DIR_NAME),
        keyCodec = Base64JsonKeyCodec(serializer<String>()),
        valueSerializer = AudioTranscriptRecord.serializer(),
    )

    private fun resolveFile(uriString: String): File? {
        if (!uriString.startsWith("file:")) return null
        return runCatching { File(URI.create(uriString)).takeIf { it.isFile && it.length() > 0L } }.getOrNull()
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

    fun getTranscriptSync(context: Context?, uriString: String): String? = readTranscript(uriString) { hash ->
        context?.let { getStore(it).loadEntry(hash)?.value }
    }

    internal fun readTranscript(uriString: String, load: (String) -> AudioTranscriptRecord?): String? {
        memoryCache[uriString]?.let { return it.text }
        val file = resolveFile(uriString) ?: return null
        val hash = uriToHash[uriString] ?: sha256(file)?.also { uriToHash[uriString] = it } ?: return null
        memoryCache[hash]?.let {
            memoryCache[uriString] = it
            return it.text
        }
        val loaded = runCatching { load(hash) }.getOrNull()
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
        val appCtx = context.applicationContext
        scheduleTranscript(uriString, appScope, history = false) {
            transcribeNow(appCtx, uriString, settings, assistant, providers, httpClient)
        }
    }

    internal fun isUploadedRecording(filesDir: File, uriString: String): Boolean {
        val file = resolveFile(uriString) ?: return false
        return runCatching {
            val target = file.canonicalFile
            target.parentFile == filesDir.resolve(FileFolders.UPLOAD).canonicalFile &&
                target.extension.lowercase() in setOf("wav", "mp3", "m4a", "mp4", "ogg", "opus", "flac", "aac", "webm", "amr")
        }.getOrDefault(false)
    }

    internal fun enqueueHistory(
        context: Context,
        uriString: String,
        settings: Settings,
        providers: ProviderManager,
        httpClient: OkHttpClient,
        appScope: CoroutineScope,
        latestSettings: () -> Settings?,
    ) {
        val asr = settings.getSelectedASRProvider() ?: return
        val appCtx = context.applicationContext
        if (!isUploadedRecording(appCtx.filesDir, uriString)) return
        scheduleTranscript(uriString, appScope, history = true) {
            historySlots.withPermit {
                // A queued recording must not follow a provider change or fall back to a chat model.
                if (latestSettings()?.getSelectedASRProvider() != asr) return@withPermit null
                transcribeNow(appCtx, uriString, settings, null, providers, httpClient, asrOnly = true)
            }
        }
    }

    private fun canSchedule(uriString: String, history: Boolean): Boolean {
        if (uriString in awaitingInline) return false
        return when (getState(uriString)) {
            AudioTranscriptState.Idle -> true
            is AudioTranscriptState.Failed -> !history
            else -> false
        }
    }

    internal fun scheduleTranscript(
        uriString: String,
        appScope: CoroutineScope,
        history: Boolean,
        transcribe: suspend () -> AudioTranscriptRecord?,
    ): Job? {
        if (!canSchedule(uriString, history)) return null
        // The disk lookup already resolved this digest, including aliases and conversation copies.
        val key = uriToHash[uriString] ?: uriString
        val pending = CompletableDeferred<AudioTranscriptRecord?>()
        if (inFlight.putIfAbsent(key, pending) != null) return null
        if (!canSchedule(uriString, history)) {
            pending.complete(null)
            inFlight.remove(key, pending)
            return null
        }
        _states.update { it + (uriString to AudioTranscriptState.Pending) }
        val job = appScope.launch(Dispatchers.IO) {
            try {
                val result = transcribe()
                val next = result?.let { AudioTranscriptState.Ready(it.text, it.source) }
                    ?: AudioTranscriptState.Failed("未配置可用转写服务或识别失败")
                finishPending(uriString, next)
                pending.complete(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "Background transcript failed cause=${error::class.simpleName}")
                finishPending(uriString, AudioTranscriptState.Failed("转写失败，点击重试"))
            }
        }
        // Cancellation can happen before the coroutine body starts.
        job.invokeOnCompletion {
            finishPending(uriString, AudioTranscriptState.Idle)
            pending.complete(null)
            inFlight.remove(key, pending)
        }
        return job
    }

    private fun finishPending(uriString: String, next: AudioTranscriptState) {
        _states.update { current ->
            if (current[uriString] is AudioTranscriptState.Pending) current + (uriString to next) else current
        }
    }

    /** Only the current input may wait for a transcript, including a rejected call's single retry. */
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
        val key = uriToHash[uriString] ?: uriString
        val pending = CompletableDeferred<AudioTranscriptRecord?>()
        val running = inFlight.putIfAbsent(key, pending)
        if (running != null) return withTimeoutOrNull(timeoutMs) { running.await()?.text }
        if (asrOnly) _states.update { it + (uriString to AudioTranscriptState.Pending) }
        try {
            val result = try {
                withTimeoutOrNull(timeoutMs) {
                    transcribeNow(context.applicationContext, uriString, settings, assistant, providers, httpClient, asrOnly)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!asrOnly) throw error
                Log.w(TAG, "ASR fallback failed cause=${error::class.simpleName}")
                null
            }
            if (asrOnly) {
                val state = result?.let { AudioTranscriptState.Ready(it.text, it.source) }
                    ?: AudioTranscriptState.Failed("未配置可用转写服务或识别失败")
                finishPending(uriString, state)
            }
            pending.complete(result)
            return result?.text
        } finally {
            if (asrOnly) finishPending(uriString, AudioTranscriptState.Idle)
            pending.complete(null)
            inFlight.remove(key, pending)
        }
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
