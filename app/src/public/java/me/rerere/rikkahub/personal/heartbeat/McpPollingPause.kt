package me.rerere.rikkahub.personal.heartbeat

import android.content.SharedPreferences
import me.rerere.rikkahub.data.ai.mcp.McpWindowActivation
import me.rerere.rikkahub.data.datastore.Settings
import kotlin.uuid.Uuid

internal data class ActivatedPollTarget(val target: PollTarget, val conversationId: Uuid, val activationSequence: Long)

// The runner serializes membership and pause transitions on Main.
internal class McpPollingPause(
    private val prefs: SharedPreferences,
    private val resumed: (String, String) -> Unit = McpPollingDiagnostics::autoResumed,
) {
    private data class Pause(val token: Any?, val sequence: Long)
    private val paused = mutableMapOf<Uuid, Pause>()

    fun coldStart() {
        val prefixes = listOf("paused:", "pause_reason:", "silent:", "owner:", "chat:", "start:")
        val edit = prefs.edit()
        prefs.all.keys.filter { key -> prefixes.any(key::startsWith) }.forEach(edit::remove)
        edit.apply()
    }

    fun pause(id: Uuid, token: Any?, sequence: Long) {
        paused[id] = Pause(token, sequence)
    }

    fun select(
        settings: Settings,
        tokens: Map<Uuid, Any>,
        activity: Map<Uuid, McpWindowActivation>,
    ): List<ActivatedPollTarget> {
        paused.keys.retainAll(activity.keys)
        paused.keys.retainAll(settings.mcpServers.filter { it.commonOptions.enable }.map { it.id }.toSet())
        return pollTargets(settings).mapNotNull { target ->
            val id = target.server
            val activation = activity[id] ?: return@mapNotNull null
            val pause = paused[id]
            if (pause != null) {
                val trigger = when {
                    activation.sequence != pause.sequence -> "manual_tool_call"
                    tokens[id] != null && tokens[id] !== pause.token -> "mcp_reconnected"
                    else -> return@mapNotNull null
                }
                paused.remove(id)
                resumed(trigger, "consecutive_failures")
            }
            ActivatedPollTarget(target, activation.conversationId, activation.sequence)
        }
    }
}
