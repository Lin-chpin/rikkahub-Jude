package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.ImageGenerationOpenAIConfig
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class ImageGenerationServiceTest {
    private val chat = Model(modelId = "gpt-6.2-astra", tools = setOf(BuiltInTools.ImageGeneration))
    private val image = Model(modelId = "gpt-image-2", type = ModelType.IMAGE)
    private val provider = ProviderSetting.OpenAI(models = listOf(chat, image))
    private val settings = Settings(providers = listOf(provider), chatModelId = chat.id)

    @Test
    fun `missing and old chat model selections are both rejected`() {
        listOf(settings, settings.copy(imageGenerationModelId = chat.id)).forEach { stored ->
            val error = assertThrows(ImageGenerationUnavailableException::class.java) {
                resolveImageGenerationTarget(stored)
            }
            assertEquals(IMAGE_MODEL_REQUIRED, error.message)
        }
    }

    @Test
    fun `selecting an image model keeps its provider and configuration`() {
        val target = resolveImageGenerationTarget(settings.copy(imageGenerationModelId = image.id))
        assertSame(image, target.model)
        assertSame(provider, target.providerSetting)
    }

    @Test
    fun `separate image API takes precedence and keeps its configured size`() {
        val target = resolveImageGenerationTarget(settings.copy(
            imageGenerationModelId = chat.id,
            imageGenerationOpenAIConfig = ImageGenerationOpenAIConfig(
                enabled = true,
                baseUrl = "https://relay.example/v1/",
                modelId = "relay-image",
                size = "768x768",
            ),
        ))

        assertEquals(ModelType.IMAGE, target.model.type)
        assertEquals("relay-image", target.model.modelId)
        assertEquals("https://relay.example/v1", (target.providerSetting as ProviderSetting.OpenAI).baseUrl)
        assertEquals(JsonPrimitive("768x768"), target.customBody.single().value)
    }
}
