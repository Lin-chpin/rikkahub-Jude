package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.MomentsPostTarget
import org.junit.Assert.assertEquals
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
            post = { scopeId, content, contextNote ->
                assertEquals(target.scopeId, scopeId)
                assertEquals("Hello", content)
                assertEquals("Context", contextNote)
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
            post = { _, _, _ -> error("Blank post reached storage") },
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
            post = { _, _, _ -> throw failure },
            publish = { error("Failed post triggered a notification") },
        )

        assertSame(failure, runCatching { tool.execute(arguments("Hello")) }.exceptionOrNull())
    }

    private fun arguments(content: String) = buildJsonObject {
        put("content", content)
        put("context_note", " Context ")
    }
}
