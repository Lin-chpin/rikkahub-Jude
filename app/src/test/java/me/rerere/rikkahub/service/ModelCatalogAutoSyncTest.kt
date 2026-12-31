package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.OpenAICodexCredentials
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.supportsAudioInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogAutoSyncTest {
    private val saved = Model(
        modelId = "a", displayName = "mine", contextLength = 42,
        customHeaders = listOf(CustomHeader("name", "value")),
        customBodies = listOf(CustomBody("key", JsonPrimitive(1))),
    )
    private val remote = Model(
        modelId = "a", contextLength = 100, contextLengthFromApi = true,
        visionFromApi = true, reasoningFromApi = true,
    )
    private val extra = Model(modelId = "b")
    private val api = ProviderSetting.OpenAI(models = listOf(saved))
    private val codex = api.copy(authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION)

    @Test
    fun refreshOnlyUpdatesSavedModelsAndKeepsUserConfiguration() {
        val google = ProviderSetting.Google(authType = GoogleAuthType.GEMINI_SUBSCRIPTION, models = api.models)
        val expected = saved.copy(
            visionFromApi = true, reasoningFromApi = true,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            abilities = listOf(ModelAbility.REASONING),
        )
        val catalog = listOf(remote, extra, extra)
        for (provider in listOf(api, codex, google)) {
            val merged = mergeSyncedProviderModels(provider, catalog)
            assertEquals(listOf(expected), merged.models)
            assertSame(merged, mergeSyncedProviderModels(merged, catalog))
            assertSame(merged, mergeSyncedProviderModels(merged, listOf(extra)))
        }
        val disabled = codex.copy(enabled = false)
        assertSame(disabled, mergeSyncedProviderModels(disabled, catalog))
    }

    @Test
    fun audioSyncKeepsExplicitUserChoicesAheadOfCatalogAndRegistryDefaults() {
        val astra = Model(modelId = "gpt-6.3-astra")
        val enabled = astra.copy(audioFromCatalog = true).withCatalogDefaults()
        val disabled = astra.copy(audioFromCatalog = false).withCatalogDefaults()
        fun sync(saved: Model, remote: Model) =
            mergeSyncedProviderModels(api.copy(models = listOf(saved)), listOf(remote)).models.single()

        val denied = sync(enabled, disabled)
        val manuallyOff = sync(disabled.copy(audioFromApi = false), enabled)
        for (model in listOf(disabled, denied, sync(denied, astra), manuallyOff)) {
            assertTrue(Modality.AUDIO !in model.inputModalities)
            assertTrue(!model.supportsAudioInput())
        }
        for (model in listOf(sync(denied, enabled), sync(enabled.copy(audioFromApi = true), disabled))) {
            assertTrue(Modality.AUDIO in model.inputModalities)
            assertTrue(model.supportsAudioInput())
        }
    }

    @Test
    fun refreshesApiWindowAndHonorsExplicitNegativeMetadata() {
        val old = saved.copy(contextLengthFromApi = true, abilities = listOf(ModelAbility.REASONING))
        val no = remote.copy(visionFromApi = false, reasoningFromApi = false)
        val merged = mergeSyncedProviderModels(api.copy(models = listOf(old)), listOf(no)).models.single()
        assertEquals(100, merged.contextLength)
        assertTrue(merged.abilities.isEmpty())
        val picked = no.copy(modelId = "gemini-4-pro").withCatalogDefaults()
        assertTrue(Modality.IMAGE !in picked.inputModalities)
        assertTrue(ModelAbility.REASONING !in picked.abilities)
    }

    @Test
    fun emptySubscriptionStaysEmptyWithoutBackgroundFetch() = runBlocking {
        val empty = codex.copy(models = emptyList())
        assertSame(empty, mergeSyncedProviderModels(empty, listOf(extra)))
        syncCatalogs(listOf(empty), { 0 }, { _, _ -> error("unexpected cooldown") },
            { error("unexpected fetch") }, { error("unexpected write") }, { throw it })
    }

    @Test
    fun batchesWritesAndRetriesOnlyFailedProviderAtSixHours() = runBlocking {
        val other = ProviderSetting.Google(authType = GoogleAuthType.GEMINI_SUBSCRIPTION, models = api.models)
        val broken = ProviderSetting.Claude(models = api.models)
        var providers = listOf<ProviderSetting>(codex, other, broken)
        var writes = 0
        val deadlines = mutableMapOf<String, Long>()
        val hour = 3600000L
        suspend fun run(hours: Long): List<String> {
            val calls = mutableListOf<String>()
            syncCatalogs(providers, { deadlines[it] ?: 0 }, { k, v -> deadlines[k] = v }, {
                calls.add(it.name)
                if (it == broken) error("offline")
                listOf(remote, extra)
            }, { merge ->
                writes++
                providers = providers.map(merge)
            }, {}, { hours * hour })
            return calls
        }
        assertEquals(3, run(0).size)
        providers.forEach { assertEquals(listOf(saved.id), it.models.map { model -> model.id }) }
        assertEquals(1, writes)
        assertTrue(run(5).isEmpty())
        assertEquals(listOf(broken.name), run(6))
        assertEquals(3, run(72).size)
        assertEquals(1, writes)
    }

    @Test
    fun changedCredentialsDiscardInFlightResultWithoutCooldown() = runBlocking {
        val switched = codex.switchAuthType(OpenAIAuthType.API_KEY)
        syncCatalogs(listOf(codex), { 0 }, { _, _ -> error("stale cooldown") }, { listOf(remote, extra) },
            { merge -> assertSame(switched, merge(switched)) }, { throw it })
    }

    @Test
    fun refreshedTokensSurviveAndGeminiAccountSwitchDiscardsOldCatalog() = runBlocking {
        val credentials = OpenAICodexCredentials("old", "refresh", "same")
        val source = codex.copy(codexCredentials = credentials)
        val refreshed = source.copy(codexCredentials = credentials.copy(accessToken = "new"))
        val google = ProviderSetting.Google(authType = GoogleAuthType.GEMINI_SUBSCRIPTION, models = api.models)
        var email = "before"
        val keys = mutableListOf<String>()
        syncCatalogs(listOf(source, google), { 0 }, { key, _ -> keys.add(key) }, { listOf(remote, extra) },
            { merge ->
                email = "after"
                val updated = merge(refreshed) as ProviderSetting.OpenAI
                assertEquals(refreshed.codexCredentials, updated.codexCredentials)
                assertEquals(saved.id, updated.models.single().id)
                assertEquals(true, updated.models.single().visionFromApi)
                assertSame(google, merge(google))
            }, { throw it }, geminiAccount = { email })
        assertEquals(1, keys.size)
    }
}
