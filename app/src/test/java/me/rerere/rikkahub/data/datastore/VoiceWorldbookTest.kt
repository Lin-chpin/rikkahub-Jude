package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_ELEVENLABS_VOICE_DIRECTOR_PROMPT
import me.rerere.rikkahub.data.ai.tools.ttsTool
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.datastore.migration.VoiceWorldbookMigration
import me.rerere.rikkahub.data.voice.effectiveVoiceWorldbook
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.tts.provider.TTSProviderSetting
import me.rerere.tts.provider.withVoiceWorldbook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class VoiceWorldbookTest {
    private val oldProviders = """[{"type":"elevenlabs","model":"eleven_v3"},{"type":"minimax"},{"type":"elevenlabs","model":"eleven_v4"}]"""

    @Test
    fun upgradeCopiesToEveryExistingElevenLabsOnlyOnce() = runBlocking {
        val before = mutablePreferencesOf(
            SettingsStore.TTS_PROVIDERS to oldProviders,
            SettingsStore.ELEVENLABS_VOICE_DIRECTOR_PROMPT to " original ",
            SettingsStore.MODE_INJECTIONS to "unchanged",
        )
        val migration = VoiceWorldbookMigration
        assertTrue(migration.shouldMigrate(before))
        val after = migration.migrate(before)
        assertFalse(migration.shouldMigrate(after))
        assertNull(after[SettingsStore.ELEVENLABS_VOICE_DIRECTOR_PROMPT])
        assertEquals("unchanged", after[SettingsStore.MODE_INJECTIONS])
        val providers = JsonInstant.decodeFromString<List<TTSProviderSetting>>(after[SettingsStore.TTS_PROVIDERS]!!)
        assertEquals(listOf(" original ", "", " original "), providers.map { it.voiceWorldbook })
        assertEquals("", providers.first().withVoiceWorldbook("").voiceWorldbook)
        assertEquals(" original ", providers.last().copyProvider(name = "renamed").voiceWorldbook)
        assertEquals("", providers.last().copyProvider(id = Uuid.random()).voiceWorldbook)
        assertFalse(migration.shouldMigrate(migration.migrate(emptyPreferences())))
        assertEquals("", TTSProviderSetting.ElevenLabs().voiceWorldbook)
    }

    @Test
    fun backupRestoresLegacyDefaultOrCustomButNeverRefillsExplicitClears() {
        fun restored(raw: String): List<String> {
            val root = JsonInstant.parseToJsonElement(SettingsJsonMigrator.migrate(raw)).jsonObject
            assertFalse("elevenLabsVoiceDirectorPrompt" in root)
            return JsonInstant.decodeFromString<List<TTSProviderSetting>>(root.getValue("ttsProviders").toString())
                .map { it.voiceWorldbook }
        }
        val default = DEFAULT_ELEVENLABS_VOICE_DIRECTOR_PROMPT
        assertEquals(listOf(default, "", default), restored("""{"ttsProviders":$oldProviders}"""))
        assertEquals(listOf("custom", "", "custom"), restored("""{"ttsProviders":$oldProviders,"elevenLabsVoiceDirectorPrompt":"custom"}"""))
        assertEquals(listOf("", "", ""), restored("""{"ttsProviders":$oldProviders,"elevenLabsVoiceDirectorPrompt":""}"""))
        val current = listOf<TTSProviderSetting>(TTSProviderSetting.ElevenLabs(), TTSProviderSetting.ElevenLabs(voiceWorldbook = "mine"))
        assertEquals(listOf("", "mine"), restored("""{"ttsProviders":${Json.encodeToString(current)}}"""))
    }

    @Test
    fun voiceToolUsesOnlyActiveWorldbookAndKeepsSchemaVendorNeutral() {
        val mini = TTSProviderSetting.MiniMax(model = "speech-2.8-hd", voiceWorldbook = "Use (sighs)")
        val plain = ttsTool(null)
        assertFalse(plain.description.contains("ElevenLabs"))
        assertFalse(plain.parameters().toString().contains("ElevenLabs"))
        for (model in listOf("speech-2.6-hd", "speech-2.6-turbo")) {
            val disabled = mini.copy(model = model)
            assertEquals(mini.voiceWorldbook, disabled.voiceWorldbook)
            assertEquals(plain.description, ttsTool(disabled.effectiveVoiceWorldbook()).description)
        }
        for (model in listOf("speech-2.8-hd", "speech-2.8-turbo")) {
            val tool = ttsTool(mini.copy(model = model).effectiveVoiceWorldbook())
            assertTrue(tool.description.endsWith("Use (sighs)"))
            assertEquals(plain.parameters(), tool.parameters())
        }
        val eleven = TTSProviderSetting.ElevenLabs(voiceWorldbook = "My guidance")
        assertEquals(plain.description, ttsTool(eleven.copy(voiceWorldbook = " ").effectiveVoiceWorldbook()).description)
        assertTrue(ttsTool(eleven.effectiveVoiceWorldbook()).description.endsWith("My guidance"))
    }
}
