package me.rerere.ai.registry

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ModelAbility
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelRegistryTest {
    @Test
    fun `DeepSeek Flash accepts image input`() {
        assertEquals(
            listOf(Modality.TEXT, Modality.IMAGE),
            ModelRegistry.MODEL_INPUT_MODALITIES.getData("deepseek-flash")
        )
    }

    @Test
    fun `DeepSeek Flash compatibility aliases accept image input`() {
        val expected = listOf(Modality.TEXT, Modality.IMAGE)
        assertEquals(expected, ModelRegistry.MODEL_INPUT_MODALITIES.getData("deepseek-flash"))
        assertEquals(expected, ModelRegistry.MODEL_INPUT_MODALITIES.getData("deepseek-v4-flash"))
        assertEquals(expected, ModelRegistry.MODEL_INPUT_MODALITIES.getData("deepseek-v4-flash-vision-exp"))
    }

    @Test
    fun `GPT 6 series models accept image input and reasoning tools`() {
        assertEquals(
            listOf(Modality.TEXT, Modality.IMAGE),
            ModelRegistry.MODEL_INPUT_MODALITIES.getData("gpt-6.2-astra"),
        )
        assertEquals(
            listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            ModelRegistry.MODEL_ABILITIES.getData("gpt-6.2-astra"),
        )
        assertEquals(
            setOf(BuiltInTools.ImageGeneration),
            ModelRegistry.MODEL_BUILT_IN_TOOLS.getData("gpt-6.2-astra"),
        )
        assertEquals(
            setOf(BuiltInTools.ImageGeneration),
            ModelRegistry.MODEL_BUILT_IN_TOOLS.getData("gpt-6.3-astra"),
        )
        assertEquals(
            emptySet<BuiltInTools>(),
            ModelRegistry.MODEL_BUILT_IN_TOOLS.getData("gpt-6.3-astra-custom"),
        )
    }

    @Test
    fun `Gemini 4 supports vision tools and reasoning`() {
        assertEquals(
            listOf(Modality.TEXT, Modality.IMAGE),
            ModelRegistry.MODEL_INPUT_MODALITIES.getData("gemini-4-neon"),
        )
        assertEquals(
            listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            ModelRegistry.MODEL_ABILITIES.getData("gemini-4-neon"),
        )
    }

    @Test
    fun `context budgets resolve recognized families and dated official aliases`() {
        val expected = mapOf(
            "gemini-2.0-flash" to 1_000_000,
            "google/gemini-2.5-pro" to 1_000_000,
            "gemini-3.1-pro-preview" to 1_000_000,
            "gemini-3.8-flash" to 1_000_000,
            "gemini-4-pro" to 1_000_000,
            "gemini-4-neon" to 1_000_000,
            "gemini-4-carbon" to 1_000_000,
            "gemini-9.12-flash" to 1_000_000,
            "gpt-6.3-astra" to 256_000,
            "gpt-6.10-luna" to 256_000,
            "openai/gpt-4.1-mini" to 1_000_000,
            "gpt-4.1-2025-04-14" to 1_000_000,
            "gpt-5" to 256_000,
            "gpt-5.4-mini" to 256_000,
            "gpt-5.6-Terra" to 256_000,
            "gpt-6.2-astra" to 256_000,
            "claude-3-haiku-20240307" to 200_000,
            "claude-3-5-sonnet-20241022" to 200_000,
            "anthropic/claude-3.7-sonnet" to 200_000,
            "claude-sonnet-4-5" to 200_000,
            "claude-opus-4.7" to 200_000,
            "gpt-4o-2024-08-06" to 128_000,
            "o1-preview" to 128_000,
            "o3-mini" to 128_000,
            "o4-mini" to 128_000,
            "deepseek-chat" to 128_000,
            "deepseek-flash" to 128_000,
            "deepseek-v4-flash" to 128_000,
            "Qwen/Qwen2.5-32B-Instruct" to 128_000,
            "Qwen/Qwen3-235B-A22B-Instruct-2507" to 128_000,
        )
        expected.forEach { (id, tokens) ->
            assertEquals(id, tokens, ModelRegistry.resolveContextLength(id))
        }
    }

    @Test
    fun `context budget does not infer unknown relays variants or non chat models`() {
        listOf(
            "", "custom-model", "my-gpt-4o", "relay/gpt-4o", "gpt-4o-custom",
            "gemini-10-pro", "gpt-6.3-unknown", "claude-5-opus", "qwen2-7b-instruct",
            "gpt-image-2", "gemini-3-pro-image", "text-embedding-3-large",
        ).forEach { id ->
            assertEquals(id, null, ModelRegistry.resolveContextLength(id))
        }
    }
}
