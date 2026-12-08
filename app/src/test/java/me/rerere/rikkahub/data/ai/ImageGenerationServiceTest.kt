package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.util.HttpException
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.ImageGenerationOpenAIConfig
import me.rerere.rikkahub.data.datastore.ImageReferenceConfig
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

    @Test
    fun `known models that cannot use references have a user-facing warning`() {
        val imagen = Model(modelId = "imagen-4.0-generate-001", displayName = "Imagen 4", type = ModelType.IMAGE)
        val google = ProviderSetting.Google(models = listOf(imagen))
        val dalle = Model(modelId = "dall-e-3", displayName = "DALL-E 3", type = ModelType.IMAGE)
        val openAI = ProviderSetting.OpenAI(models = listOf(dalle))

        assertEquals("Imagen 4", unsupportedImageReferenceModelName(ImageGenerationTarget(google, imagen)))
        assertEquals("DALL-E 3", unsupportedImageReferenceModelName(ImageGenerationTarget(openAI, dalle)))
        assertEquals(null, unsupportedImageReferenceModelName(ImageGenerationTarget(provider, image)))
    }

    @Test
    fun `enabled identity references with no assistant image return a clear warning`() {
        assertEquals(
            "当前助手未配置生图参考图，本次未启用锁脸。",
            imageReferenceWarning(
                requestedSubjects = setOf(ImageReferenceSubject.ASSISTANT),
                config = ImageReferenceConfig(enabled = true),
                resolvedReference = null,
            ),
        )
    }

    @Test
    fun `reference warning is absent for empty subjects and reports partial subject coverage`() {
        val config = ImageReferenceConfig(enabled = true)
        val resolved = ResolvedImageReference(
            paths = listOf("assistant.png"),
            promptPrefix = "Keep the assistant identity.",
            subjects = setOf(ImageReferenceSubject.ASSISTANT),
        )

        assertEquals(null, imageReferenceWarning(emptySet(), config, resolved))
        assertEquals(
            "部分主体没有已启用的参考图；实际附带：assistant。",
            imageReferenceWarning(
                requestedSubjects = setOf(ImageReferenceSubject.USER, ImageReferenceSubject.ASSISTANT),
                config = config,
                resolvedReference = resolved,
            ),
        )
    }

    @Test
    fun `provider request failure keeps safe endpoint reference and warning metadata`() = runBlocking {
        val warning = "当前助手未配置生图参考图，本次未启用锁脸。"
        val providerError = HttpException("secret response body", 429)
        val failure = assertThrows(ImageGenerationRequestException::class.java) {
            runBlocking {
                executeImageGenerationRequest(
                    endpoint = "images/edits",
                    referenceSubjectsUsed = setOf(ImageReferenceSubject.ASSISTANT),
                    warning = warning,
                ) { throw providerError }
            }
        }

        assertEquals("images/edits", failure.endpoint)
        assertEquals(setOf(ImageReferenceSubject.ASSISTANT), failure.referenceSubjectsUsed)
        assertEquals(warning, failure.warning)
        assertEquals("Image generation request failed.", failure.message)
        assertEquals(providerError, failure.cause)
    }
}
