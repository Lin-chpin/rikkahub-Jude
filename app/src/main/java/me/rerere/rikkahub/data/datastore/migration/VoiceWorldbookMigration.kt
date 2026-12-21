package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_ELEVENLABS_VOICE_DIRECTOR_PROMPT
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant

internal object VoiceWorldbookMigration : DataMigration<Preferences> {
    private val completed = booleanPreferencesKey("voice_worldbooks_migrated")

    override suspend fun shouldMigrate(currentData: Preferences): Boolean = currentData[completed] != true

    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        val legacy = remove(SettingsStore.ELEVENLABS_VOICE_DIRECTOR_PROMPT)
        this[SettingsStore.TTS_PROVIDERS]?.let { encoded ->
            val providers = JsonInstant.parseToJsonElement(encoded).jsonArray
            val migrated = migrateVoiceWorldbooks(providers, legacy)
            if (migrated != providers) this[SettingsStore.TTS_PROVIDERS] = migrated.toString()
        }
        this[completed] = true
    }

    override suspend fun cleanUp() = Unit
}

// Patch only legacy entries so backup restores preserve explicit clears and unknown provider fields.
internal fun migrateVoiceWorldbooks(providers: JsonArray, legacy: String?): JsonArray =
    JsonArray(providers.map { provider ->
        if (provider is JsonObject && provider["type"] == JsonPrimitive("elevenlabs") && "voiceWorldbook" !in provider) {
            JsonObject(provider + ("voiceWorldbook" to JsonPrimitive(legacy ?: DEFAULT_ELEVENLABS_VOICE_DIRECTOR_PROMPT)))
        } else {
            provider
        }
    })
