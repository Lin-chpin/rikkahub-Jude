package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.utils.JsonInstant
import java.util.UUID

internal fun Model.withFetchedContextLength(fetched: Model): Model {
    if (modelId != fetched.modelId || (contextLength?.let { it > 0 } == true && !contextLengthFromApi)) return this
    val window = fetched.contextLength?.takeIf { it > 0 } ?: return this
    return copy(contextLength = window, contextLengthFromApi = true)
}

internal fun CompressOpenAIConfig.withSelectedModelContext(model: Model): CompressOpenAIConfig {
    val sameModel = modelId.trim() == model.modelId.trim()
    if (sameModel && contextLength?.let { it > 0 } == true && !contextLengthFromApi) return this
    val window = model.contextLength?.takeIf { it > 0 }
    return copy(
        modelId = model.modelId,
        contextLength = window ?: contextLength?.takeIf { sameModel },
        contextLengthFromApi = window != null || (sameModel && contextLengthFromApi),
        contextLengthFallbackConfirmed = sameModel && contextLengthFallbackConfirmed,
    )
}

private val manualWindows = stringPreferencesKey("manual_model_context_windows")

private fun CompressOpenAIConfig.windowKey(): String {
    val identity = baseUrl.trimEnd('/') + "\u0000" + modelId.trim()
    return "api:" + UUID.nameUUIDFromBytes(identity.toByteArray())
}

private fun Settings.manualContextWindows(): Map<String, Int> = buildMap {
    for (provider in providers) {
        for (model in provider.models) {
            val length = model.contextLength ?: continue
            if (!model.contextLengthFromApi && length >= 4_000) {
                put("${provider.id}:${model.id}:${model.modelId}", length)
            }
        }
    }
    with(compressOpenAIConfig) {
        if (modelId.isNotBlank() && !contextLengthFromApi && contextLength != null && contextLength >= 4_000) {
            put(windowKey(), contextLength)
        }
    }
}

// Rebuild from the active settings so removing models and importing a backup also remove obsolete overrides.
internal fun MutablePreferences.writeManualContextWindows(settings: Settings) {
    val windows = settings.manualContextWindows()
    if (windows.isEmpty()) remove(manualWindows) else this[manualWindows] = JsonInstant.encodeToString(windows)
}

internal fun Settings.restoreManualContextWindows(preferences: Preferences): Settings {
    val encoded = preferences[manualWindows] ?: return this
    val windows = try {
        JsonInstant.decodeFromString<Map<String, Int>>(encoded)
    } catch (_: IllegalArgumentException) {
        return this
    }
    return restoreManualContextWindows(windows)
}

internal fun Settings.keepManualContextWindowsFrom(previous: Settings): Settings =
    if (providers == previous.providers && compressOpenAIConfig == previous.compressOpenAIConfig) this
    else restoreManualContextWindows(previous.manualContextWindows())

private fun Settings.restoreManualContextWindows(windows: Map<String, Int>): Settings {
    if (windows.isEmpty()) return this
    // Clearing the field confirms fallback explicitly. A catalog refresh or a stale provider copy does not.
    fun needsRestore(length: Int?, fromApi: Boolean, confirmed: Boolean) =
        fromApi || (!confirmed && (length ?: 0) <= 0)

    val api = compressOpenAIConfig
    val apiLength = if (needsRestore(api.contextLength, api.contextLengthFromApi, api.contextLengthFallbackConfirmed)) {
        windows[api.windowKey()]?.takeIf { it >= 4_000 }
    } else null
    return copy(
        compressOpenAIConfig = if (apiLength == null) api else api.copy(
            contextLength = apiLength, contextLengthFromApi = false, contextLengthFallbackConfirmed = false,
        ),
        providers = providers.map { provider ->
            val models = provider.models.map { model ->
                val length = windows["${provider.id}:${model.id}:${model.modelId}"]
                if (length != null && length >= 4_000 &&
                    needsRestore(model.contextLength, model.contextLengthFromApi, model.contextLengthFallbackConfirmed)
                ) model.copy(contextLength = length, contextLengthFromApi = false, contextLengthFallbackConfirmed = false)
                else model
            }
            if (models == provider.models) provider else provider.copyProvider(models = models)
        },
    )
}
