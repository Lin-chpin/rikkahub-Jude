package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.GenerationMaintenanceGate
import me.rerere.rikkahub.data.datastore.AssistantImageReference
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.ui.pages.assistant.withAssistantRemoved
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class StorageCleanupPlanTest {
    private val live = Assistant(id = Uuid.random())
    private val deleted = Assistant(id = Uuid.random())
    private val active = live.id.toString()
    private val dead = deleted.id.toString()
    private val chat = Uuid.random().toString()
    private val old = Uuid.random().toString()
    private val owners = mapOf(chat to active, old to dead)
    private val books = listOf("assistant:$dead", "conversation:$old", "assistant:$active",
        "conversation:$chat", null, "external:$dead").map { Lorebook(emergentMemoryOwnerKey = it) }
    private val settings = Settings(assistants = listOf(live), lorebooks = books)

    @Test
    fun orphanReferenceRemovalPreservesSharedPathForLiveOwners() {
        val retained = AssistantImageReference(active, "shared.png")
        val source = settings.copy(imageReferenceConfig = settings.imageReferenceConfig.copy(
            userImagePath = "shared.png",
            assistantRefs = listOf(retained, AssistantImageReference(dead, "shared.png")),
        ))
        val after = planStorageCleanup(source, owners, emptyMap()).projectSettings(source)
        assertEquals(listOf(retained), after.imageReferenceConfig.assistantRefs)
        assertEquals("shared.png", after.imageReferenceConfig.userImagePath)
    }

    @Test
    fun removalKeepsSharedBooksAndOtherOwners() {
        val updated = settings.copy(assistants = listOf(live, deleted))
            .withAssistantRemoved(deleted.id, setOf(old))
        assertEquals(books.drop(2), updated?.lorebooks)
    }

    @Test
    fun orphanPlanSeparatesPersonaProfilesMemoryAndAutomaticRemoval() {
        val orphan = Uuid.random().toString()
        val counts = mapOf(
            "node" to mapOf(chat to 10, old to 7),
            "moment" to mapOf(chat to 5, dead to 4, old to 2),
            "question" to mapOf(active to 9, dead to 1),
            "memory" to mapOf("conversation:$chat" to 20, "conversation:$old" to 3, dead to 2, "global" to 4),
            "profile" to mapOf(orphan to 0),
        )
        val plan = planStorageCleanup(settings, owners, counts)
        assertEquals(mapOf(old to dead), plan.owners)
        assertEquals(setOf(orphan, dead, old), plan.scopes)
        assertEquals(books.take(2).map { it.id }.toSet(), plan.books)
        assertEquals(listOf(7, 6, 1, 5), listOf(plan.nodes, plan.moments, plan.questions, plan.memories))
        assertEquals(setOf(dead, old), planStorageCleanup(settings, owners, counts, dead).scopes)
        assertTrue(planStorageCleanup(settings.copy(assistants = listOf(live, deleted)), owners, counts, dead)
            .owners.isEmpty())
    }

    @Test
    fun generationAndCleanupExcludeOneAnotherAndReleaseAfterCancellation() = runBlocking {
        val gate = GenerationMaintenanceGate()
        val pause = CompletableDeferred<Unit>()
        val running = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.track(flow<Unit> { pause.await() }).collect()
        }
        try {
            gate.whileIdle { fail("busy") }
        } catch (_: StorageBusyException) {
            running.cancelAndJoin()
        }
        val cleanup = launch(start = CoroutineStart.UNDISPATCHED) { gate.whileIdle { pause.await() } }
        var started = false
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.track(flow<Unit> { started = true }).collect()
        }
        assertFalse(started)
        cleanup.cancelAndJoin()
        waiting.join()
        assertTrue(started)
        gate.whileIdle { assertTrue(waiting.isCompleted) }
    }
}
