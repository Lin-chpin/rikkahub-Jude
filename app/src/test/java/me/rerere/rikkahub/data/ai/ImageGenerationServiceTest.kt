package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.util.HttpException
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.rikkahub.data.datastore.AssistantImageReference
import me.rerere.rikkahub.data.datastore.ImageGenerationOpenAIConfig
import me.rerere.rikkahub.data.datastore.ImageReferenceConfig
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
    fun referenceDiagnosticsFollowTheConfiguredHostAndModel() {
        val model = image.copy(modelId = "qwen-image-3.0")
        val baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1"
        val dedicated = resolveImageGenerationTarget(settings.copy(
            imageGenerationOpenAIConfig = ImageGenerationOpenAIConfig(
                enabled = true, baseUrl = "$baseUrl/", modelId = model.modelId,
            ),
        ))
        assertEquals("images/generations", imageGenerationEndpoint(dedicated, hasReferences = true))
        assertEquals("images/generations", imageGenerationEndpoint(dedicated, hasReferences = false))
        val selected = resolveImageGenerationTarget(settings.copy(
            providers = listOf(provider.copy(baseUrl = baseUrl, models = listOf(model))),
            imageGenerationModelId = model.id,
        ))
        assertEquals("images/generations", imageGenerationEndpoint(selected, hasReferences = true))
        assertEquals("images/edits", imageGenerationEndpoint(selected.copy(model = image), hasReferences = true))
        for (url in listOf(
            "https://dashscope.aliyuncs.com.example.org/compatible-mode/v1",
            "https://example.org/compatible-mode/v1",
            "$baseUrl/relay",
            "https://dashscope.aliyuncs.com:8443/compatible-mode/v1",
        )) {
            val relay = selected.copy(providerSetting = provider.copy(baseUrl = url))
            assertEquals("images/edits", imageGenerationEndpoint(relay, hasReferences = true))
            assertEquals("images/generations", imageGenerationEndpoint(relay, hasReferences = false))
        }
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
    fun `first person hands and cup ignores a mistaken assistant reference`() {
        val assistantId = "assistant-id"
        val prompt = "First-person perspective, POV looking down at my hands holding a cup of coffee."
        val config = ImageReferenceConfig(
            enabled = true,
            assistantRefs = listOf(AssistantImageReference(assistantId, "assistant.png")),
        )
        val requestSettings = settings.copy(imageReferenceConfig = config)
        val guarded = guardImageReferenceSubjects(prompt, setOf(ImageReferenceSubject.ASSISTANT))
        val resolvedReference = if (guarded.skippedReason == null) {
            resolveImageReference(config, assistantId, "Rikka", guarded.referenceSubjects)
        } else {
            null
        }

        val plan = createImageGenerationRequestPlan(
            target = ImageGenerationTarget(provider, image),
            params = ImageGenerationParams(model = image, prompt = prompt),
            settings = requestSettings,
            guardedSubjects = guarded,
            resolvedReference = resolvedReference,
        )

        assertEquals(emptySet<ImageReferenceSubject>(), guarded.referenceSubjects)
        assertEquals(IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV, guarded.skippedReason)
        assertEquals("images/generations", plan.endpoint)
        assertEquals(0, plan.referenceCount)
        assertTrue(plan.params.referenceImages.isEmpty())
        assertEquals(prompt, plan.params.prompt)
        assertNull(plan.warning)
        assertEquals(IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV, plan.referenceSkippedReason)
    }

    @Test
    fun `first person edit keeps the chat image when identity references are skipped`() {
        val prompt = "First-person perspective, edit the background around my hands."
        val params = ImageGenerationParams(model = image, prompt = prompt, referenceImages = listOf("chat.jpg"))
        val plan = createImageGenerationRequestPlan(
            target = ImageGenerationTarget(provider, image),
            params = params,
            settings = settings,
            guardedSubjects = guardImageReferenceSubjects(prompt, emptySet()),
            resolvedReference = null,
        )

        assertEquals("images/edits", plan.endpoint)
        assertEquals(1, plan.referenceCount)
        assertEquals(listOf("chat.jpg"), plan.params.referenceImages)
        assertTrue(plan.params.prompt.startsWith("Reference image 1 is a source image from this chat."))
        assertTrue(plan.params.prompt.endsWith(prompt))
        assertTrue(plan.referenceSubjectsUsed.isEmpty())
    }

    @Test
    fun `assistant identity is numbered before chat sources on both image providers`() {
        val config = ImageReferenceConfig(
            enabled = true,
            assistantRefs = listOf(AssistantImageReference("assistant-id", "assistant.png")),
        )
        val subjects = setOf(ImageReferenceSubject.ASSISTANT)
        val prompt = "Edit the background of this assistant portrait."
        val resolvedReference = resolveImageReference(config, "assistant-id", "Rikka", subjects)
        val targets = listOf(
            ImageGenerationTarget(provider, image) to "images/edits",
            ImageGenerationTarget(
                ProviderSetting.Google(),
                Model(modelId = "gemini-test-image", type = ModelType.IMAGE),
            ) to "generateContent",
        )
        targets.forEach { (target, endpoint) ->
            val plan = createImageGenerationRequestPlan(
                target = target,
                params = ImageGenerationParams(model = target.model, prompt = prompt, referenceImages = listOf("chat.jpg")),
                settings = settings.copy(imageReferenceConfig = config),
                guardedSubjects = guardImageReferenceSubjects(prompt, subjects),
                resolvedReference = resolvedReference,
            )

            assertEquals(endpoint, plan.endpoint)
            assertEquals(listOf("assistant.png", "chat.jpg"), plan.params.referenceImages)
            assertEquals(subjects, plan.referenceSubjectsUsed)
            assertEquals(2, plan.referenceCount)
            assertTrue(plan.params.prompt.startsWith("Reference image 1 is Rikka."))
            assertTrue(plan.params.prompt.contains("\n\nReference image 2 is a source image from this chat."))
        }
    }

    @Test
    fun `face visible assistant selfie keeps identity reference edits`() {
        val assistantId = "assistant-id"
        val prompt = "A clear front-facing selfie of the assistant with her face clearly visible."
        val config = ImageReferenceConfig(
            enabled = true,
            assistantRefs = listOf(AssistantImageReference(assistantId, "assistant.png")),
        )
        val guarded = guardImageReferenceSubjects(prompt, setOf(ImageReferenceSubject.ASSISTANT))
        val resolvedReference = resolveImageReference(config, assistantId, "Rikka", guarded.referenceSubjects)

        val plan = createImageGenerationRequestPlan(
            target = ImageGenerationTarget(provider, image),
            params = ImageGenerationParams(model = image, prompt = prompt),
            settings = settings.copy(imageReferenceConfig = config),
            guardedSubjects = guarded,
            resolvedReference = resolvedReference,
        )

        assertEquals(setOf(ImageReferenceSubject.ASSISTANT), guarded.referenceSubjects)
        assertNull(guarded.skippedReason)
        assertEquals("images/edits", plan.endpoint)
        assertEquals(1, plan.referenceCount)
        assertEquals(listOf("assistant.png"), plan.params.referenceImages)
        assertTrue(plan.params.prompt.contains("recognizable facial identity"))
        assertTrue(plan.params.prompt.contains("Follow the requested pose, head angle, expression, gaze"))
        assertTrue(plan.params.prompt.contains("do not copy the reference photo's pose, expression, gaze"))
        assertNull(plan.referenceSkippedReason)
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
