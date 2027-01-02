package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import me.rerere.ai.provider.Model
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AutoCompressConfig
import me.rerere.rikkahub.data.model.CompressionTimeMode
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.*
import org.junit.Test

class CompressionPreferencesTest {
    private val defaults = AutoCompressConfig(
        enabled = true, timeMode = CompressionTimeMode.STORY_TIME,
        triggerTokens = 85_000, contextTokens = 100_000, keepRecentMessages = 27,
    )
    private val custom = defaults.copy(
        timeMode = CompressionTimeMode.REAL_TIME, triggerTokens = 60_000,
        contextTokens = 90_000, keepRecentMessages = 12,
    )

    @Test fun defaultReplacesAllExistingOverridesAndAllowsSubsequentLocalChanges() {
        for (separatePrompt in listOf(true, false)) {
            val owner = Assistant(allowConversationSystemPrompt = separatePrompt)
            val other = Assistant()
            val original = Settings(assistants = listOf(owner, other))
            val old = Conversation.ofId(Uuid.random(), owner.id).copy(compressedSummary = "existing")
                .withLocalCompression(owner, custom)
            assertEquals(custom, owner.compressionFor(old))
            val saved = original.withCompressionDefaults(owner.id, defaults)
            val assistant = Json.decodeFromString<Assistant>(Json.encodeToString(saved.assistants.first()))
            assertEquals(other, saved.assistants.last())
            assertEquals(original.providers, saved.providers)
            val fresh = newExternalConversation(Uuid.random(), assistant)
            val inherited = assistant.autoCompressConfig!!
            assertEquals(defaults, inherited.copy(defaultsRevision = null))
            assertEquals(inherited, assistant.compressionFor(old))
            assertEquals(inherited, assistant.compressionFor(fresh))
            assertEquals(CompressionTimeMode.STORY_TIME, old.withEffectiveTime(assistant).compressionTimeMode)
            assertEquals("existing", old.withEffectiveTime(assistant).compressedSummary)
            val local = old.withLocalCompression(assistant, custom)
            val restored = Json.decodeFromString<Conversation>(Json.encodeToString(local))
            assertEquals(custom, assistant.compressionFor(restored)?.copy(defaultsRevision = null))
            assertEquals(CompressionTimeMode.REAL_TIME, restored.withEffectiveTime(assistant).compressionTimeMode)
            assertEquals(inherited, assistant.compressionFor(fresh))
            val again = saved.withCompressionDefaults(owner.id, defaults).assistants.first()
            assertNotEquals(inherited.defaultsRevision, again.autoCompressConfig?.defaultsRevision)
            assertEquals(again.autoCompressConfig, again.compressionFor(restored))
        }
    }

    @Test fun onlyCompleteEffectiveSettingsLetChatsSkipSetup() {
        val owner = Assistant()
        val chat = Conversation.ofId(Uuid.random(), owner.id).withCompressionTimeMode(CompressionTimeMode.REAL_TIME)
        assertFalse(owner.hasCompleteCompressionFor(chat))
        for (incomplete in listOf(
            defaults.copy(timeMode = null), defaults.copy(triggerTokens = null), defaults.copy(contextTokens = null),
            defaults.copy(contextTokens = 0), defaults.copy(triggerTokens = -1), defaults.copy(keepRecentMessages = 0),
        )) {
            val assistant = owner.copy(autoCompressConfig = incomplete.copy(defaultsRevision = Uuid.random()))
            assertFalse(assistant.hasCompleteCompressionFor(chat))
            assertNull(assistant.inheritedCompressionRevision(chat))
        }
        val local = chat.withLocalCompression(owner, custom)
        assertTrue(owner.hasCompleteCompressionFor(local))
        assertNull(owner.inheritedCompressionRevision(local))
        assertFalse(owner.hasCompleteCompressionFor(newExternalConversation(Uuid.random(), owner)))
    }

    @Test fun inheritedDefaultsCanBeClearedWithoutLeavingCopiesInUntouchedChats() {
        for (separate in listOf(false, true)) {
            val owner = Assistant(allowConversationSystemPrompt = separate)
            val other = Assistant()
            val saved = Settings(assistants = listOf(owner, other)).withCompressionDefaults(owner.id, defaults)
            val assistant = saved.assistants.first()
            val revision = requireNotNull(assistant.autoCompressConfig?.defaultsRevision)
            val fresh = newExternalConversation(Uuid.random(), assistant)
            val legacyCopy = fresh.copy(autoCompressConfig = assistant.autoCompressConfig)
            val old = Conversation.ofId(Uuid.random(), owner.id).withLocalCompression(owner, custom)
            for (chat in listOf(fresh, legacyCopy, old)) {
                assertEquals(revision, assistant.inheritedCompressionRevision(chat))
                assertTrue(assistant.hasCompleteCompressionFor(chat))
            }
            assertNull(assistant.inheritedCompressionRevision(fresh.withLocalCompression(assistant, custom)))
            val inherited = old.withInheritedCompression(owner.id, defaults)
            assertNull(inherited.autoCompressConfig)
            assertTrue(inherited.compressionTimeModeConfirmed)
            assertEquals(defaults.timeMode, inherited.compressionTimeMode)
            val cleared = saved.withoutCompressionDefaults(owner.id, revision)
            val reset = cleared.assistants.first()
            assertNull(reset.autoCompressConfig)
            assertNull(reset.defaultCompressionTimeMode)
            assertEquals(other, cleared.assistants.last())
            assertFalse(reset.hasCompleteCompressionFor(fresh))
            assertFalse(reset.hasCompleteCompressionFor(legacyCopy))
            assertEquals(custom, reset.compressionFor(inherited.withLocalCompression(reset, custom)))
            val newer = saved.withCompressionDefaults(owner.id, custom)
            assertTrue(runCatching { newer.withoutCompressionDefaults(owner.id, revision) }.isFailure)
        }
    }

    @Test fun oldDataKeepsLegacyScopeUntilFirstExplicitSave() {
        val legacy = Json.decodeFromString<AutoCompressConfig>("""{"keepRecentMessages":40}""")
        val assistant = Assistant(autoCompressConfig = legacy)
        val chat = Conversation.ofId(Uuid.random(), assistant.id).copy(autoCompressConfig = AutoCompressConfig())
        assertEquals(legacy, assistant.compressionFor(chat))
        assertEquals(chat.autoCompressConfig, assistant.copy(allowConversationSystemPrompt = true).compressionFor(chat))
        val attempt = chat.withLocalCompression(assistant, custom)
        assertEquals(chat.autoCompressConfig, attempt.rollbackSummarySave(attempt, chat).autoCompressConfig)
        val newer = attempt.withLocalCompression(assistant, defaults)
        assertEquals(newer.autoCompressConfig, newer.rollbackSummarySave(attempt, chat).autoCompressConfig)
    }

    @Test fun separateSummarizerKeepsChatProtectionAndOverflowRepairIsScoped() {
        val chat = Model(modelId = "chat", contextLength = 32_000)
        val initial = Settings()
        val settings = initial.copy(compressOpenAIConfig = initial.compressOpenAIConfig.copy(
            enabled = true, modelId = "summary", contextLength = 128_000,
        ))
        val budget = resolveCompressionContextBudget(settings, chat, defaults)
        assertFalse(budget.usesChatModel)
        assertEquals(100_000, budget.modelContextTokens)
        assertEquals(32_000, budget.chatWindow)
        assertTrue(compressionTriggerExceedsChatWindow(defaults.triggerTokens, budget.chatWindow))
        val repair = defaults.copy(contextTokens = 24_000).withSavedWindow(defaults, budget, chat, true)
        val repaired = resolveCompressionContextBudget(settings, chat, repair)
        assertEquals(24_000, repaired.chatWindow)
        assertEquals(100_000, repaired.modelContextTokens)
        val other = chat.copy(id = Uuid.random())
        assertEquals(32_000, resolveCompressionContextBudget(settings, other, repair).chatWindow)
        val firstRepair = defaults.copy(contextTokens = 24_000).withSavedWindow(null, budget, chat, true)
        assertEquals(128_000, resolveCompressionContextBudget(settings, chat, firstRepair).modelContextTokens)
        val shared = resolveCompressionContextBudget(initial, chat, custom)
        assertTrue(shared.usesChatModel)
        assertEquals(90_000, shared.chatWindow)
    }

    @Test fun scopedWindowAndTriggerAreUsedWithoutChangingSharedSettings() {
        val settings = Settings()
        val budget = resolveCompressionContextBudget(settings, null, custom)
        assertEquals(90_000, budget.modelContextTokens)
        assertEquals(50_000, effectiveAutoCompressionTriggerTokens(budget, 50_000, custom))
        assertEquals(60_000, effectiveAutoCompressionTriggerTokens(budget, null, custom))
        assertFalse(budget.showUnknownHintBadge)
        assertEquals(128_000, resolveCompressionContextBudget(settings, null).modelContextTokens)
    }
}
