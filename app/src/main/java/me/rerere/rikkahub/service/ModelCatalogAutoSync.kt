package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.util.safeFailureDiagnostic
import me.rerere.rikkahub.data.ai.gemini.GeminiOAuthAccountRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.datastore.withFetchedContextLength
import kotlin.time.Duration.Companion.hours

private val ProviderSetting.subscription: Boolean
    get() = when (this) {
        is ProviderSetting.OpenAI -> authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION
        is ProviderSetting.Google -> authType == GoogleAuthType.GEMINI_SUBSCRIPTION
        is ProviderSetting.Claude -> false
    }

private fun <T> List<T>.withCapability(value: T, supported: Boolean?): List<T> = when {
    supported == false -> this - value
    supported == true && value !in this -> this + value
    else -> this
}

internal fun Model.withCatalogDefaults(): Model {
    if (type != ModelType.CHAT) return this
    return copy(
        inputModalities = (inputModalities + ModelRegistry.MODEL_INPUT_MODALITIES.getData(modelId))
            .distinct().withCapability(Modality.IMAGE, visionFromApi)
            .withCapability(Modality.AUDIO, audioFromApi ?: audioFromCatalog),
        outputModalities = (outputModalities + ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(modelId)).distinct(),
        abilities = (abilities + ModelRegistry.MODEL_ABILITIES.getData(modelId))
            .distinct().withCapability(ModelAbility.REASONING, reasoningFromApi),
    )
}

internal fun mergeSyncedProviderModels(provider: ProviderSetting, fetched: List<Model>): ProviderSetting {
    if (!provider.enabled) return provider
    val catalog = fetched.filter { it.modelId.isNotBlank() }.associateBy { it.modelId }
    val models = provider.models.map { saved ->
        val remote = catalog[saved.modelId] ?: return@map saved
        val updated = saved.withFetchedContextLength(remote)
        val vision = remote.visionFromApi ?: saved.visionFromApi
        val reasoning = remote.reasoningFromApi ?: saved.reasoningFromApi
        val audio = remote.audioFromCatalog ?: saved.audioFromCatalog
        updated.copy(
            inputModalities = (saved.inputModalities + remote.inputModalities).distinct()
                .withCapability(Modality.IMAGE, vision)
                .withCapability(Modality.AUDIO, saved.audioFromApi ?: audio),
            abilities = (saved.abilities + remote.abilities).distinct()
                .withCapability(ModelAbility.REASONING, reasoning),
            visionFromApi = vision,
            reasoningFromApi = reasoning,
            audioFromCatalog = audio,
        )
    }
    return if (models == provider.models) provider else provider.copyProvider(models = models)
}

internal class ModelCatalogAutoSync(
    context: Context,
    private val settings: SettingsStore,
    private val manager: ProviderManager,
    private val gemini: GeminiOAuthAccountRepository,
) {
    private val preferences by lazy { context.getSharedPreferences("model_catalog_sync", Context.MODE_PRIVATE) }
    private val mutex = Mutex()

    suspend fun onForeground() {
        if (!mutex.tryLock()) return
        try {
            delay(8_000)
            syncCatalogs(
                geminiAccount = { gemini.account.value?.email },
                providers = settings.settingsFlow.first { !it.init }.providers,
                nextRun = { preferences.getLong(it, 0L) },
                schedule = { key, time -> preferences.edit().putLong(key, time).apply() },
                fetch = { manager.getProviderByType(it).listModels(it) },
                update = { merge ->
                    settings.update { current -> current.copy(providers = current.providers.map(merge)) }
                },
                report = { Log.w("ModelCatalogAutoSync", it.safeFailureDiagnostic()) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ModelCatalogAutoSync", e.safeFailureDiagnostic())
        } finally {
            mutex.unlock()
        }
    }
}

private data class CatalogChange(val source: ProviderSetting, val models: List<Model>, val key: String) {
    fun matches(current: ProviderSetting): Boolean {
        if (source == current) return true
        // Fetching the Codex catalog can itself rotate the credentials in SettingsStore.
        if (source !is ProviderSetting.OpenAI || current !is ProviderSetting.OpenAI || !source.subscription) return false
        val account = source.codexCredentials?.accountId?.takeIf { it.isNotBlank() } ?: return false
        return current.codexCredentials?.accountId == account &&
            current.copy(codexCredentials = source.codexCredentials) == source
    }
}

private fun ProviderSetting.scheduleKey(geminiAccount: () -> String?): String {
    val account = when {
        !subscription -> null
        this is ProviderSetting.Google -> geminiAccount()
        this is ProviderSetting.OpenAI -> codexCredentials?.accountId
        else -> null
    }
    val identity = account?.let { java.util.UUID.nameUUIDFromBytes(it.toByteArray()) }
    return "$id:$subscription:$identity"
}

internal suspend fun syncCatalogs(
    providers: List<ProviderSetting>,
    nextRun: (String) -> Long,
    schedule: (String, Long) -> Unit,
    fetch: suspend (ProviderSetting) -> List<Model>,
    update: suspend ((ProviderSetting) -> ProviderSetting) -> Unit,
    report: (Exception) -> Unit,
    now: () -> Long = System::currentTimeMillis,
    geminiAccount: () -> String? = { null },
) {
    val changes = mutableMapOf<Uuid, CatalogChange>()
    for (provider in providers) {
        if (!provider.enabled || provider.models.isEmpty()) continue
        val key = provider.scheduleKey(geminiAccount)
        if (nextRun(key) > now()) continue
        try {
            currentCoroutineContext().ensureActive()
            val catalog = fetch(provider)
            currentCoroutineContext().ensureActive()
            check(catalog.any { it.modelId.isNotBlank() }) { "Empty model catalog" }
            val merged = mergeSyncedProviderModels(provider, catalog)
            if (merged == provider) {
                schedule(key, now() + 72.hours.inWholeMilliseconds)
            } else {
                changes[provider.id] = CatalogChange(provider, merged.models, key)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            schedule(key, now() + 6.hours.inWholeMilliseconds)
            report(e)
        }
    }
    if (changes.isEmpty()) return
    // Only apply a response to the exact configuration that requested it. A concurrent
    // edit, removal or auth switch must win and remain eligible on the next foreground.
    val applied = mutableSetOf<String>()
    try {
        update { current ->
            val change = changes[current.id]
            if (change != null && change.matches(current) && current.scheduleKey(geminiAccount) == change.key) {
                applied.add(change.key)
                current.copyProvider(models = change.models)
            } else current
        }
        applied.forEach { schedule(it, now() + 72.hours.inWholeMilliseconds) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        changes.values.forEach { schedule(it.key, now() + 6.hours.inWholeMilliseconds) }
        report(e)
    }
}
