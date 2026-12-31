package me.rerere.rikkahub.personal.heartbeat

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import kotlinx.coroutines.*
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class McpPollingPauseTest {
    private val target = PollTarget(Uuid.random(), "open_watch_cinema_tick")
    private val a = ActivatedPollTarget(target, Uuid.random(), 1)
    private val b = ActivatedPollTarget(target, Uuid.random(), 3)

    @Test fun connectionCannotActivateOrResurrectAnUnboundServer() {
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, _, _ ->
            error("Selection must not access persistent state")
        } as SharedPreferences
        val pause = McpPollingPause(prefs) { _, _ -> error("Stale pause") }
        val id = target.server
        val owner = Assistant(mcpServers = setOf(id))
        val server = McpServerConfig.SseTransportServer(id, McpCommonOptions(tools = listOf(McpTool(name = target.tool))))
        val state = Settings(assistantId = owner.id, assistants = listOf(owner), mcpServers = listOf(server))
        val token = Any()
        val tokens = mapOf(id to token)
        val active = mapOf(id to McpWindowActivation(a.conversationId, 1))
        assertTrue(pause.select(state, tokens, emptyMap()).isEmpty())
        assertEquals(listOf(a), pause.select(state, emptyMap(), active))
        pause.pause(id, token, 1)
        assertTrue(pause.select(state, mapOf(id to Any()), emptyMap()).isEmpty())
        assertEquals(listOf(a), pause.select(state, tokens, active))
    }

    @Test fun renewKeepsWorkerAndSwitchDrainsItBeforeStartingReplacement() = runBlocking {
        val events = mutableListOf<String>()
        val jobs = PollingJobs { _, seq -> events += "clear $seq" }
        suspend fun apply(vararg targets: ActivatedPollTarget) {
            jobs.reconcile(targets.toList(), { true }) { binding ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    val seq = binding.initial.activationSequence
                    events += "start $seq"
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { yield(); events += "closed $seq" }
                    }
                }
            }
        }
        apply(a)
        apply(a.copy(activationSequence = 2))
        assertEquals(listOf("start 1"), events)
        apply(b)
        assertEquals(listOf("start 1", "clear 2", "closed 1", "start 3"), events)
        apply()
        assertEquals(listOf("clear 3", "closed 3"), events.takeLast(2))
    }

    @Test fun terminalWorkerCannotAdoptNewCallDuringCleanup() {
        val cleared = mutableListOf<Long>()
        val binding = PollBinding(a) { _, seq -> cleared += seq }
        binding.stop("consecutive_failures")
        assertFalse(binding.renew(a.copy(activationSequence = 2)))
        binding.stop()
        assertEquals(listOf(1L), cleared)
    }
}
