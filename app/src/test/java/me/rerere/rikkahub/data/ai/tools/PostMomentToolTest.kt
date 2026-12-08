package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ImageReferenceSubject
import me.rerere.rikkahub.service.MomentsPostTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class PostMomentToolTest {
    @Test
    fun sendsNotificationAfterSavingToTheRequestedScope() = runBlocking {
        val target = MomentsPostTarget(Uuid.random(), Uuid.random(), "Assistant")
        val momentId = Uuid.random()
        val events = mutableListOf<String>()
        val tool = postMomentTool(
            target = target,
            post = { scopeId, content, contextNote, imageUris, imageDescription ->
                assertEquals(target.scopeId, scopeId)
                assertEquals("Hello", content)
                assertEquals("Context", contextNote)
                assertTrue(imageUris.isEmpty())
                assertEquals("", imageDescription)
                events.add("saved")
                momentId
            },
            publish = {
                assertSame(target, it)
                events.add("notified")
            },
        )

        val result = tool.execute(arguments(" Hello ")).single() as UIMessagePart.Text

        assertEquals(listOf("saved", "notified"), events)
        assertEquals("{\"success\":true,\"moment_id\":\"$momentId\"}", result.text)
    }

    @Test
    fun refusesEmptyPostsWithoutSavingOrNotifying() = runBlocking {
        val tool = postMomentTool(
            target = MomentsPostTarget(Uuid.random(), null, "Assistant"),
            post = { _, _, _, _, _ -> error("Blank post reached storage") },
            publish = { error("Blank post triggered a notification") },
        )

        val response = tool.execute(arguments(" ")).single() as UIMessagePart.Text
        assertTrue(response.text.contains("content is required"))
    }

    @Test
    fun aFailedSaveDoesNotNotify() = runBlocking {
        val failure = IllegalStateException("Save failed")
        val tool = postMomentTool(
            target = MomentsPostTarget(Uuid.random(), null, "Assistant"),
            post = { _, _, _, _, _ -> throw failure },
            publish = { error("Failed post triggered a notification") },
        )

        assertSame(failure, runCatching { tool.execute(arguments("Hello")) }.exceptionOrNull())
    }

    @Test
    fun optionalImageIsGeneratedAndSavedWithTheMomentBeforeNotification() = runBlocking {
        val target = MomentsPostTarget(Uuid.random(), null, "Assistant")
        val momentId = Uuid.random()
        val events = mutableListOf<String>()
        val tool = postMomentTool(
            target = target,
            post = { _, content, _, imageUris, imageDescription ->
                assertEquals("Hello", content)
                assertEquals(listOf("content://generated/1"), imageUris)
                assertEquals("a photo of me and Assistant", imageDescription)
                events.add("saved")
                momentId
            },
            publish = { events.add("notified") },
            allowMomentImageGeneration = true,
            generateImage = { prompt, subjects ->
                assertEquals("a photo of me and Assistant", prompt)
                assertEquals(setOf(ImageReferenceSubject.USER, ImageReferenceSubject.ASSISTANT), subjects)
                events.add("generated")
                MomentImageArtifact(
                    uri = "content://generated/1",
                    referenceSubjectsUsed = subjects,
                    endpoint = "images/edits",
                )
            },
        )

        val response = tool.execute(arguments(
            content = "Hello",
            imagePrompt = "a photo of me and Assistant",
            referenceSubjects = listOf("user", "assistant"),
        )).single() as UIMessagePart.Text

        assertEquals(listOf("generated", "saved", "notified"), events)
        assertTrue(response.text.contains("\"endpoint\":\"images/edits\""))
    }

    @Test
    fun failedImageGenerationDoesNotSaveOrPublishTheMoment() = runBlocking {
        val privatePath = "/data/user/0/me.rerere.rikkahub/files/generated_moment.jpg: EACCES"
        var failureReason: String? = null
        val tool = postMomentTool(
            target = MomentsPostTarget(Uuid.random(), null, "Assistant"),
            post = { _, _, _, _, _ -> error("Failed image reached post") },
            publish = { error("Failed image triggered a notification") },
            allowMomentImageGeneration = true,
            generateImage = { _, _ -> throw IllegalStateException(privatePath) },
            onImageGenerationFailure = { reason -> failureReason = reason },
        )

        val response = tool.execute(arguments("Hello", imagePrompt = "illustrate this"))
            .single() as UIMessagePart.Text

        assertEquals("Image generation failed; the Moment was not published.", failureReason)
        assertTrue(response.text.contains("\"published\":false"))
        assertTrue(response.text.contains("Image generation failed; the Moment was not published."))
        assertFalse(response.text.contains(privatePath))
    }

    @Test
    fun imageFieldsAreAbsentWhenImageGenerationIsDisabled() {
        val tool = postMomentTool(
            target = MomentsPostTarget(Uuid.random(), null, "Assistant"),
            post = { _, _, _, _, _ -> Uuid.random() },
            publish = {},
        )

        val schema = tool.parameters() as InputSchema.Obj
        assertFalse("image_prompt" in schema.properties)
        assertFalse("reference_subjects" in schema.properties)
    }

    @Test
    fun forcedImagePromptIsRejectedWhenImageGenerationIsDisabled() = runBlocking {
        val tool = postMomentTool(
            target = MomentsPostTarget(Uuid.random(), null, "Assistant"),
            post = { _, _, _, _, _ -> error("Disabled image request reached post") },
            publish = { error("Disabled image request triggered a notification") },
        )

        val response = tool.execute(arguments("Hello", imagePrompt = "draw something"))
            .single() as UIMessagePart.Text
        assertTrue(response.text.contains("Image generation is unavailable"))
        assertTrue(response.text.contains("\"published\":false"))
    }

    private fun arguments(
        content: String,
        imagePrompt: String? = null,
        referenceSubjects: List<String> = emptyList(),
    ) = buildJsonObject {
        put("content", content)
        put("context_note", " Context ")
        imagePrompt?.let { put("image_prompt", it) }
        if (referenceSubjects.isNotEmpty()) {
            put("reference_subjects", buildJsonArray { referenceSubjects.forEach { add(it) } })
        }
    }
}
