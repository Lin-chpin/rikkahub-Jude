package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.rikkahub.data.ai.ImageReferenceSubject
import me.rerere.rikkahub.data.ai.ImageGenerationTarget
import me.rerere.rikkahub.data.ai.ImageGenerationRequestException
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ImageGenerationToolTest {
    private val target = ImageGenerationTarget(
        providerSetting = ProviderSetting.OpenAI(),
        model = Model(modelId = "image-model", type = ModelType.IMAGE),
    )

    @Test
    fun explicitEmptySubjectsStayTextOnlyEvenWhenPromptMentionsPeople() {
        val subjects = parseImageReferenceSubjects(
            value = buildJsonArray { },
            prompt = "A portrait of me with Mira",
        )

        assertTrue(subjects.isEmpty())
    }

    @Test
    fun missingSubjectsAreInferredOnlyFromClearIdentityLanguage() {
        val userAndAssistant = parseImageReferenceSubjects(
            value = JsonNull,
            prompt = "Draw me standing with you in a garden portrait",
        )
        val scenery = parseImageReferenceSubjects(
            value = null,
            prompt = "A mountain landscape with a lake and pine trees",
        )

        assertEquals(setOf(ImageReferenceSubject.USER, ImageReferenceSubject.ASSISTANT), userAndAssistant)
        assertTrue(scenery.isEmpty())
    }

    @Test
    fun promptReferenceArrayAcceptsOnlyKnownSubjects() {
        val assistantOnly = parseImageReferenceSubjects(
            value = buildJsonArray { add("assistant") },
            prompt = "A flower field",
        )

        assertEquals(setOf(ImageReferenceSubject.ASSISTANT), assistantOnly)
    }

    @Test
    fun flowerNameAloneDoesNotTriggerAnIdentityReference() {
        val subjects = parseImageReferenceSubjects(
            value = JsonNull,
            prompt = "A rose garden with white flowers and no people",
        )

        assertTrue(subjects.isEmpty())
    }

    @Test
    fun genericGroupAndToolingLanguageDoNotTriggerIdentityReferences() {
        val group = parseImageReferenceSubjects(
            value = null,
            prompt = "A portrait of two people at a garden wedding",
        )
        val tooling = parseImageReferenceSubjects(
            value = null,
            prompt = "A user interface illustration with assistant-style text",
        )

        assertTrue(group.isEmpty())
        assertTrue(tooling.isEmpty())
    }

    @Test
    fun explicitUserExclusionDoesNotInferTheirIdentityReference() {
        val subjects = parseImageReferenceSubjects(
            value = JsonNull,
            prompt = "Draw a cat with you in a garden; keep me out of the image",
        )

        assertEquals(setOf(ImageReferenceSubject.ASSISTANT), subjects)
    }

    @Test
    fun explicitUserExclusionWithDoNotIncludeDoesNotInferTheirIdentityReference() {
        val subjects = parseImageReferenceSubjects(
            value = JsonNull,
            prompt = "Draw you with a dog, but don't include me",
        )

        assertEquals(setOf(ImageReferenceSubject.ASSISTANT), subjects)
    }

    @Test
    fun explicitChineseUserExclusionDoesNotInferTheirIdentityReference() {
        val subjects = parseImageReferenceSubjects(
            value = JsonNull,
            prompt = "画我和你在花园里，但不要把我画进去",
        )

        assertEquals(setOf(ImageReferenceSubject.ASSISTANT), subjects)
    }

    @Test
    fun explicitAssistantExclusionDoesNotInferItsIdentityReference() {
        val subjects = parseImageReferenceSubjects(
            value = JsonNull,
            prompt = "Draw me, but not with you",
        )

        assertEquals(setOf(ImageReferenceSubject.USER), subjects)
    }

    @Test
    fun explicitAssistantExclusionWithDoNotIncludeDoesNotInferItsIdentityReference() {
        val subjects = parseImageReferenceSubjects(
            value = JsonNull,
            prompt = "Draw me with a dog, but don't include you",
        )

        assertEquals(setOf(ImageReferenceSubject.USER), subjects)
    }

    @Test
    fun schemaUsesRequiredImagesArrayWithOneToFourStrictPhotoSlots() {
        val schema = imageGenerationToolParameters()
        val images = schema.properties["images"]!!.jsonObject
        val imageSlot = images["items"]!!.jsonObject
        val slotProperties = imageSlot["properties"]!!.jsonObject

        assertEquals(listOf("images"), schema.required)
        assertFalse(schema.properties.containsKey("prompt"))
        assertFalse(schema.properties.containsKey("number_of_images"))
        assertEquals("1", images["minItems"]!!.jsonPrimitive.contentOrNull)
        assertEquals("4", images["maxItems"]!!.jsonPrimitive.contentOrNull)
        assertEquals(listOf("prompt", "reference_subjects"), imageSlot["required"]!!.let { value ->
            value as kotlinx.serialization.json.JsonArray
        }.map { it.jsonPrimitive.contentOrNull })
        assertTrue(slotProperties.containsKey("aspect_ratio"))
    }

    @Test
    fun parsesIndependentSlotsWithDifferentAspectRatiosAndReferenceSubjects() {
        val slots = parseImageGenerationSlots(buildJsonObject {
            put("images", buildJsonArray {
                add(buildJsonObject {
                    put("prompt", "A portrait of Mira in a garden")
                    put("aspect_ratio", "portrait")
                    put("reference_subjects", buildJsonArray { add("assistant") })
                })
                add(buildJsonObject {
                    put("prompt", "A latte on a wooden table")
                    put("aspect_ratio", "landscape")
                    put("reference_subjects", buildJsonArray { })
                })
            })
        })

        assertEquals(2, slots.size)
        assertEquals(ImageAspectRatio.PORTRAIT, slots[0].aspectRatio)
        assertEquals(setOf(ImageReferenceSubject.ASSISTANT), slots[0].referenceSubjects)
        assertEquals(ImageAspectRatio.LANDSCAPE, slots[1].aspectRatio)
        assertTrue(slots[1].referenceSubjects.isEmpty())
    }

    @Test
    fun legacyTopLevelPromptNormalizesToExactlyOneSlotEvenIfItHasOldCount() {
        val slots = parseImageGenerationSlots(buildJsonObject {
            put("prompt", "A single photo of a cup of tea")
            put("aspect_ratio", "landscape")
            put("reference_subjects", buildJsonArray { })
            put("number_of_images", 4)
        })

        assertEquals(1, slots.size)
        assertEquals("A single photo of a cup of tea", slots.single().prompt)
        assertEquals(ImageAspectRatio.LANDSCAPE, slots.single().aspectRatio)
        assertTrue(slots.single().referenceSubjects.isEmpty())
        assertEquals(1, slots.single().toParams(target).numOfImages)
    }

    @Test
    fun rejectsEmptyTooLargeAndIncompleteSlotArrays() {
        val empty = buildJsonObject { put("images", buildJsonArray { }) }
        val tooMany = buildJsonObject {
            put("images", buildJsonArray {
                repeat(5) {
                    add(buildJsonObject {
                        put("prompt", "Photo $it")
                        put("reference_subjects", buildJsonArray { })
                    })
                }
            })
        }
        val missingSubjects = buildJsonObject {
            put("images", buildJsonArray {
                add(buildJsonObject { put("prompt", "A mountain") })
            })
        }

        listOf(empty, tooMany, missingSubjects).forEach { arguments ->
            assertThrows(ToolExecutionException::class.java) {
                parseImageGenerationSlots(arguments)
            }
        }
    }

    @Test
    fun generatesSlotsConcurrentlyAndReturnsResultsInInputOrderWithOneImagePerSlot() = runBlocking {
        val slots = listOf(
            ImageGenerationSlot("Portrait", ImageAspectRatio.PORTRAIT, setOf(ImageReferenceSubject.ASSISTANT)),
            ImageGenerationSlot("Landscape", ImageAspectRatio.LANDSCAPE, emptySet()),
        )
        val bothStarted = CompletableDeferred<Unit>()
        val started = AtomicInteger()
        val received = mutableListOf<Pair<Int, ImageGenerationSlot>>()

        val results = generateImageSlotsConcurrently(slots) { index, slot ->
            synchronized(received) { received += index to slot }
            val params = slot.toParams(target)
            assertEquals(1, params.numOfImages)
            if (started.incrementAndGet() == slots.size) bothStarted.complete(Unit)
            withTimeout(2_000) { bothStarted.await() }
            if (index == 0) delay(20)
            "${params.prompt}:${params.aspectRatio}"
        }

        assertEquals(listOf(0, 1), results.map { it.index })
        assertEquals(listOf("Portrait:PORTRAIT", "Landscape:LANDSCAPE"), results.map { it.value })
        assertEquals(listOf(0, 1), received.map { it.first }.sorted())
        assertEquals(setOf(ImageReferenceSubject.ASSISTANT), received.single { it.first == 0 }.second.referenceSubjects)
        assertTrue(received.single { it.first == 1 }.second.referenceSubjects.isEmpty())
    }

    @Test
    fun retainsSuccessfulSlotsWhenAnotherSlotFails() = runBlocking {
        val results = generateImageSlotsConcurrently(listOf("first", "second")) { index, value ->
            if (index == 1) error("provider unavailable")
            value.uppercase()
        }

        assertEquals(listOf(0, 1), results.map { it.index })
        assertEquals("FIRST", results[0].value)
        assertNull(results[0].error)
        assertNull(results[1].value)
        assertEquals("provider unavailable", results[1].error?.message)
    }

    @Test
    fun throwsClearFailureWhenEverySlotFails() {
        val error = IllegalStateException("service unavailable")
        val allFailed = listOf(
            StoredImageGenerationSlot(0, null, null, error),
            StoredImageGenerationSlot(1, null, null, error),
        )

        val failure = assertThrows(ToolExecutionException::class.java) {
            ensureAnyImageSlotSucceeded(allFailed)
        }

        assertEquals("image_generation_all_slots_failed", failure.code)
        assertEquals(error, failure.cause)
    }

    @Test
    fun failedSlotSummaryKeepsRequestMetadataAndNeverSerializesProviderBody() {
        val warning = "当前助手未配置生图参考图，本次未启用锁脸。"
        val providerError = HttpException("secret response body", 429)
        val slot = StoredImageGenerationSlot(
            index = 1,
            execution = null,
            image = null,
            error = ImageGenerationRequestException(
                endpoint = "images/edits",
                referenceSubjectsUsed = setOf(ImageReferenceSubject.ASSISTANT),
                warning = warning,
                cause = providerError,
            ),
        )

        val serialized = slot.toSummaryJson().toString()
        val summary = Json.parseToJsonElement(serialized).jsonObject

        assertEquals("images/edits", summary.getValue("endpoint").jsonPrimitive.contentOrNull)
        assertEquals(warning, summary.getValue("warning").jsonPrimitive.contentOrNull)
        assertEquals("image_generation_request_failed", summary.getValue("error_code").jsonPrimitive.contentOrNull)
        assertEquals("生图请求失败。", summary.getValue("error").jsonPrimitive.contentOrNull)
        assertEquals(
            listOf("assistant"),
            summary.getValue("reference_subjects_used").jsonArray.map { it.jsonPrimitive.contentOrNull },
        )
        assertFalse(serialized.contains("secret response body"))
        assertFalse(serialized.contains("429"))
    }
}
