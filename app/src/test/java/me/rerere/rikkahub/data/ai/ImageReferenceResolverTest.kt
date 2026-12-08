package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.datastore.AssistantImageReference
import me.rerere.rikkahub.data.datastore.ImageReferenceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageReferenceResolverTest {
    private val config = ImageReferenceConfig(
        enabled = true,
        userImagePath = "user.png",
        assistantRefs = listOf(
            AssistantImageReference("other", "other.png"),
            AssistantImageReference("current", "current.png"),
        ),
    )

    @Test
    fun orderedImagesAreBoundToTheCurrentParticipants() {
        val result = resolveImageReference(
            config, "current", "Mira", setOf(ImageReferenceSubject.ASSISTANT, ImageReferenceSubject.USER),
        )!!
        assertEquals(listOf("user.png", "current.png"), result.paths)
        assertTrue(result.promptPrefix.startsWith("Reference image 1 is the user, and Reference image 2 is Mira."))
        assertFalse("other" in result.promptPrefix)
    }

    @Test
    fun unselectedAndDisabledReferencesNeverLeaveTheirSlots() {
        assertNull(resolveImageReference(config, "current", "Mira", emptySet()))
        assertNull(resolveImageReference(config, "unknown", "Mira", setOf(ImageReferenceSubject.ASSISTANT)))
        assertNull(resolveImageReference(config.copy(enabled = false), "current", "Mira", setOf(ImageReferenceSubject.USER)))
        val disabled = config.copy(userEnabled = false, assistantRefs = config.assistantRefs.map {
            if (it.assistantId == "current") it.copy(enabled = false) else it
        })
        assertNull(resolveImageReference(disabled, "current", "Mira", ImageReferenceSubject.entries.toSet()))
    }

    @Test
    fun aSingleSelectedReferenceAlwaysUsesImageNumberOne() {
        val user = resolveImageReference(config, "current", "Mira", setOf(ImageReferenceSubject.USER))!!
        val assistant = resolveImageReference(config, "current", "Mira", setOf(ImageReferenceSubject.ASSISTANT))!!
        assertEquals(listOf("user.png"), user.paths)
        assertTrue(user.promptPrefix.startsWith("Reference image 1 is the user."))
        assertEquals(listOf("current.png"), assistant.paths)
        assertTrue(assistant.promptPrefix.startsWith("Reference image 1 is Mira."))
    }
}
