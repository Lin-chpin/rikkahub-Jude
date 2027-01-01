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
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ImageReferenceSubject
import me.rerere.rikkahub.data.ai.IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV
import me.rerere.rikkahub.data.ai.ImageGenerationTarget
import me.rerere.rikkahub.data.ai.ImageGenerationRequestException
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.rikkahub.data.ai.guardImageReferenceSubjects
import me.rerere.rikkahub.data.ai.toolExecutionFailure
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.messagesForGeneration
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class ImageGenerationToolTest {
    @get:Rule
    val appFiles = TemporaryFolder()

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
        assertEquals("3", slotProperties["source_image_indices"]?.jsonObject?.get("maxItems")?.jsonPrimitive?.content)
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
    fun passesOrderedOriginalChatImagesToTheSlotWithoutIdentitySubjects() {
        val upload = appFiles.newFolder(FileFolders.UPLOAD).resolve("upload.png").apply { writeText("uploaded image") }
        val generated = appFiles.newFolder(FileFolders.IMAGES).resolve("generated.png").apply { writeText("generated image") }
        val messages = listOf(
            UIMessage.user("use this image").copy(parts = listOf(UIMessagePart.Image(upload.toURI().toString()))),
            UIMessage.assistant("generated image").copy(parts = listOf(
                UIMessagePart.Tool("call-1", IMAGE_GENERATION_TOOL_NAME, "{}", listOf(
                    UIMessagePart.Text("result"),
                    UIMessagePart.Image(generated.toURI().toString()),
                )),
            )),
        )
        val arguments = Json.parseToJsonElement(
            """{"images":[{"prompt":"First-person view of hands. Edit the source.","reference_subjects":[],"source_image_indices":[1]},{"prompt":"Combine the references","reference_subjects":[],"source_image_indices":[2,1]}]}""",
        ).jsonObject
        val slots = parseImageGenerationSlots(arguments)
        val urls = chatImageUrlsNewestFirst(messages)
        val params = slots.map { slot ->
            slot.toParams(target, resolveChatImagePaths(slot.sourceImageIndices, urls, appFiles.root))
        }

        assertEquals(listOf(generated.canonicalPath), params[0].referenceImages)
        assertEquals(listOf(upload.canonicalPath, generated.canonicalPath), params[1].referenceImages)
        assertTrue(slots[0].referenceSubjects.isEmpty())
        assertEquals(IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV, slots[0].referenceSkippedReason)
    }

    @Test
    fun newestToolStepWinsWithoutReintroducingExpandedCompressedImages() {
        val archived = MessageNode.of(UIMessage.user("").copy(parts = listOf(UIMessagePart.Image("archived.png"))))
        val older = UIMessage.user("").copy(parts = listOf(UIMessagePart.Image("older.png")))
        val generated = UIMessagePart.Tool(
            "generate", IMAGE_GENERATION_TOOL_NAME, "{}", listOf(UIMessagePart.Image("generated.png")),
        )
        val assistant = UIMessage.assistant("").copy(parts = listOf(generated))
        val newest = UIMessagePart.Tool("mcp", "other_tool", "{}", listOf(UIMessagePart.Image("newest.png")))
        val toolStep = listOf(assistant.copy(parts = listOf(generated, newest)))
        val expanded = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(archived, MessageNode.of(older), MessageNode.of(assistant)),
            compressedMessageNodeIds = setOf(archived.id),
            compressedSummary = "Earlier image",
        )

        assertEquals(
            listOf("newest.png", "generated.png", "older.png"),
            chatImageUrlsNewestFirst(chatImageReferenceMessages(expanded, listOf(older, assistant), toolStep)),
        )
    }

    @Test
    fun regenerationDoesNotSeeLaterImagesOrReopenNewlyCompressedSteps() {
        fun image(name: String) = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Image(name)))
        val previous = image("before")
        val nowHidden = MessageNode.of(image("hidden"))
        val after = image("after")
        val step = image("step")
        val live = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode.of(previous), nowHidden, MessageNode.of(after)),
            compressedMessageNodeIds = setOf(nowHidden.id),
        )
        val initial = listOf(previous, nowHidden.currentMessage)
        assertEquals(listOf("step", "before"), chatImageUrlsNewestFirst(
            chatImageReferenceMessages(live, initial, initial + step),
        ))
        assertEquals(listOf("before"), chatImageUrlsNewestFirst(
            chatImageReferenceMessages(live, listOf(previous), listOf(nowHidden.currentMessage)),
        ))
    }

    @Test
    fun unavailableImageDoesNotShiftOtherIndicesAndIsReportedAsSuch() {
        val uploadDir = appFiles.newFolder(FileFolders.UPLOAD)
        val existing = uploadDir.resolve("older.png").apply { writeText("uploaded image") }
        val missing = uploadDir.resolve("newer.png")
        val outsideAttachments = appFiles.newFile("not-a-chat-attachment.png")
        val urls = listOf(missing, existing, outsideAttachments).map { it.toURI().toString() }

        assertEquals(listOf(existing.canonicalPath), resolveChatImagePaths(listOf(2), urls, appFiles.root))
        listOf(0, 1, 3, 4).forEach { index ->
            val error = assertThrows(ChatImageReferenceMissingException::class.java) {
                resolveChatImagePaths(listOf(index), urls, appFiles.root)
            }
            val slot = StoredImageGenerationSlot(0, null, null, error)
            assertEquals(CHAT_IMAGE_REFERENCE_MISSING, slot.toSummaryJson()["error_code"]?.jsonPrimitive?.content)
            val failure = assertThrows(ToolExecutionException::class.java) {
                ensureAnyImageSlotSucceeded(listOf(slot))
            }
            assertEquals(CHAT_IMAGE_REFERENCE_MISSING, failure.code)
            assertTrue(toolExecutionFailure("execution", failure).contains(CHAT_IMAGE_REFERENCE_MISSING))
        }
    }

    @Test
    fun rejectsNonIntegerIndicesAndMoreThanThreeReferences() {
        listOf("[\"1\"]", "[1.5]", "[1,2,3,4]").forEach { indices ->
            val arguments = Json.parseToJsonElement(
                """{"images":[{"prompt":"Edit","reference_subjects":[],"source_image_indices":$indices}]}""",
            ).jsonObject
            val failure = assertThrows(ToolExecutionException::class.java) { parseImageGenerationSlots(arguments) }
            assertEquals("invalid_arguments", failure.code)
        }
    }

    @Test
    fun firstPersonHandsAndCupSlotDropsMistakenAssistantReference() {
        val slots = parseImageGenerationSlots(buildJsonObject {
            put("images", buildJsonArray {
                add(buildJsonObject {
                    put("prompt", "First-person perspective, POV looking down at hands holding a cup.")
                    put("reference_subjects", buildJsonArray { add("assistant") })
                })
            })
        })

        assertTrue(slots.single().referenceSubjects.isEmpty())
        assertEquals(IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV, slots.single().referenceSkippedReason)
    }

    @Test
    fun assistantInFrameKeepsIdentityReferenceWhenFaceIsCovered() {
        val guarded = guardImageReferenceSubjects(
            "A mirror selfie of the assistant, with her face covered by a phone.",
            setOf(ImageReferenceSubject.ASSISTANT),
        )

        assertEquals(setOf(ImageReferenceSubject.ASSISTANT), guarded.referenceSubjects)
        assertNull(guarded.skippedReason)
    }

    @Test
    fun explicitlyAbsentAssistantDoesNotKeepMistakenIdentityReference() {
        val guarded = guardImageReferenceSubjects(
            "第一人称视角，助手没有入镜，只拍手和杯子。",
            setOf(ImageReferenceSubject.ASSISTANT),
        )

        assertTrue(guarded.referenceSubjects.isEmpty())
        assertEquals(IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV, guarded.skippedReason)
    }

    @Test
    fun explicitNoFacePhrasesDropMistakenIdentityReferences() {
        val prompts = listOf(
            "no face visible, a hand holding a cup",
            "no visible face, phone covering face",
            "face not visible, arm stretched across her eyes",
            "No face visible; empty room in the background.",
            "don't show my face, hands holding a cup",
            "Do not show my face, looking down at a table",
            "without showing my face, first-person view",
            "don't include my face, hands holding a cup",
            "no face visible, a hand holding a cup",
            "First-person shot looking down at my hands and a cup",
            "Without face, just a hand holding the cup",
            "不露脸，手拿着杯子",
            "不要露脸，手拿着杯子",
            "画我但不要露脸，只拍手和杯子",
            "只拍手部和杯子，不拍脸",
        )

        prompts.forEach { prompt ->
            val guarded = guardImageReferenceSubjects(
                prompt,
                setOf(ImageReferenceSubject.ASSISTANT),
            )
            assertTrue("$prompt must skip identity references", guarded.referenceSubjects.isEmpty())
            assertEquals(IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV, guarded.skippedReason)
        }
    }

    @Test
    fun clearFaceRequestIsNotSuppressedByASeparateBackgroundNoFaceClause() {
        listOf(
            "A front-facing selfie with my face clearly visible; no faces are visible in the background.",
            "A front-facing selfie with my face clearly visible; no visible faces in the background.",
            "A front-facing selfie with my face clearly visible; no other faces in the background.",
        ).forEach { prompt ->
            val guarded = guardImageReferenceSubjects(prompt, setOf(ImageReferenceSubject.USER))

            assertEquals(prompt, setOf(ImageReferenceSubject.USER), guarded.referenceSubjects)
            assertNull(prompt, guarded.skippedReason)
        }
    }

    @Test
    fun explicitVisibleFaceInPovKeepsIdentityReference() {
        val guarded = guardImageReferenceSubjects(
            "First-person perspective looking into a mirror; my face is clearly visible in the reflection.",
            setOf(ImageReferenceSubject.USER),
        )

        assertEquals(setOf(ImageReferenceSubject.USER), guarded.referenceSubjects)
        assertNull(guarded.skippedReason)
    }

    @Test
    fun noFaceSkipReasonIsRecordedWithoutAUserWarning() {
        val slot = StoredImageGenerationSlot(
            index = 0,
            execution = null,
            image = UIMessagePart.Image("content://generated/1"),
            error = null,
            requestedReferenceSkippedReason = IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV,
        )

        val summary = slot.toSummaryJson()

        assertEquals(
            IMAGE_REFERENCE_SKIPPED_NO_FACE_OR_POV,
            summary.getValue("reference_skipped_reason").jsonPrimitive.contentOrNull,
        )
        assertEquals(JsonNull, summary.getValue("warning"))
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

    @Test
    fun failedSlotSummaryIncludesStructuredRateLimitTimingWhenPresent() {
        val providerError = HttpException(
            "secret response body",
            statusCode = 429,
            retryAfterSeconds = 900L,
            quotaResetAt = "2026-12-11T13:30:00Z",
        )
        val slot = StoredImageGenerationSlot(
            index = 0,
            execution = null,
            image = null,
            error = ImageGenerationRequestException(
                endpoint = "v1internal:generateContent",
                referenceSubjectsUsed = emptySet(),
                warning = null,
                cause = providerError,
            ),
        )

        val serialized = slot.toSummaryJson().toString()
        val summary = Json.parseToJsonElement(serialized).jsonObject

        assertEquals("900", summary.getValue("retry_after_seconds").jsonPrimitive.contentOrNull)
        assertEquals("2026-12-11T13:30:00Z", summary.getValue("quota_reset_at").jsonPrimitive.contentOrNull)
        assertTrue(summary.getValue("error").jsonPrimitive.contentOrNull.orEmpty().contains("2026-12-11 21:30:00"))
        assertFalse(serialized.contains("secret response body"))
    }
}
