package me.rerere.rikkahub.ui.components.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import me.rerere.rikkahub.data.repository.AssistantAlbumImage
import me.rerere.rikkahub.data.repository.AssistantAlbumLocation
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class LocalAlbumSelectionTest {
    @Test fun crossAlbumSelectionKeepsOrderAndAllowsReplacingAFullSelection() {
        val first = image(Uuid.random(), "first")
        val second = image(Uuid.random(), "second")
        val third = image(first.assistantId, "third")
        val selection = LocalAlbumSelection(2)
        selection.toggle(first)
        selection.toggle(second)
        selection.toggle(third)
        assertEquals(listOf(first, second), selection.selected)
        selection.toggle(first)
        selection.toggle(third)
        assertEquals(listOf(second, third), selection.selected)
    }

    @Test fun singleSlotUsesStableIdentityForDeselectingAndNeverExceedsTheLimit() {
        val first = image(Uuid.random(), "first")
        val second = image(first.assistantId, "second")
        val selection = LocalAlbumSelection(1)
        selection.toggle(first)
        selection.toggle(second)
        assertEquals(listOf(first), selection.selected)
        selection.toggle(first.copy())
        assertTrue(selection.selected.isEmpty())
        selection.toggle(second)
        assertEquals(listOf(second), selection.selected)
    }

    @Test fun resolutionPreservesSelectedOrderAcrossAlbums() = runBlocking {
        val images = listOf(image(Uuid.random(), "first"), image(Uuid.random(), "second"))
        val requested = mutableListOf<String>()
        val result = resolveLocalAlbumSelection(images, 2) { requested += it; "resolved:$it" }
        assertEquals(images.map { it.imageUrl }, requested)
        assertEquals(requested.map { "resolved:$it" }, result)
    }

    @Test fun aMissingSourceRejectsTheWholeBatchInsteadOfReturningPartialSuccess() = runBlocking {
        val images = listOf(image(Uuid.random(), "first"), image(Uuid.random(), "deleted"))
        val result = resolveLocalAlbumSelection(images, 2) { if (it == images.last().imageUrl) null else it }
        assertNull(result)
    }

    @Test fun emptyAndOverLimitSelectionsNeverResolveOrImportAnySource() = runBlocking {
        val images = listOf(image(Uuid.random(), "first"), image(Uuid.random(), "second"))
        var calls = 0
        assertNull(resolveLocalAlbumSelection(emptyList(), 2) { calls++; it })
        assertNull(resolveLocalAlbumSelection(images, 1) { calls++; it })
        assertEquals(0, calls)
    }

    @Test fun cancellationPropagatesWithoutReturningASelection() = runBlocking {
        val failure = CancellationException("picker dismissed")
        val actual = runCatching {
            resolveLocalAlbumSelection<String>(listOf(image(Uuid.random(), "first")), 1) { throw failure }
        }.exceptionOrNull()
        assertTrue(actual is CancellationException)
        assertEquals(failure.message, actual?.message)
    }

    private fun image(owner: Uuid, name: String): AssistantAlbumImage {
        val location = AssistantAlbumLocation(0, null, "file:///$name.png", null)
        return AssistantAlbumImage(
            assistantId = owner, conversationId = Uuid.random(), conversationTitle = "chat",
            nodeId = Uuid.random(), messageId = Uuid.random(), variantIndex = 0,
            createdAt = LocalDateTime(2026, 12, 11, 12, 0), location = location, layout = listOf(location),
        )
    }
}
