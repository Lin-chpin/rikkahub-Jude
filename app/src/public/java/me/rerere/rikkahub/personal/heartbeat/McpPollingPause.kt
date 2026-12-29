package me.rerere.rikkahub.personal.heartbeat

import android.content.SharedPreferences
import me.rerere.rikkahub.data.datastore.Settings
import kotlin.uuid.Uuid

// The runner serializes membership and pause transitions on Main.
internal class McpPollingPause(
    private val prefs: SharedPreferences,
    private val resumed: (String, String) -> Unit = McpPollingDiagnostics::autoResumed,
) {
    private data class Pause(val token: Any?, val activity: Long?)
    private val paused = mutableMapOf<Uuid, Pause>()

    fun coldStart() {
        val prefixes = listOf("paused:", "pause_reason:", "silent:", "owner:", "chat:", "start:")
        val edit = prefs.edit()
        prefs.all.keys.filter { key -> prefixes.any(key::startsWith) }.forEach(edit::remove)
        edit.apply()
    }

    fun pause(id: Uuid, token: Any?, activity: Long?) {
        paused[id] = Pause(token, activity)
    }

    fun select(
        settings: Settings,
        active: List<PollTarget>,
        tokens: Map<Uuid, Any>,
        activity: Map<Uuid, Long>,
    ): List<PollTarget> {
        paused.keys.retainAll(settings.mcpServers.filter { it.commonOptions.enable }.map { it.id }.toSet())
        return pollTargets(settings).filter { target ->
            val id = target.server
            val pause = paused[id]
            if (pause != null) {
                val trigger = when {
                    activity[id] != null && activity[id] != pause.activity -> "manual_tool_call"
                    tokens[id] != null && tokens[id] !== pause.token -> "mcp_reconnected"
                    else -> return@filter false
                }
                paused.remove(id)
                resumed(trigger, "consecutive_failures")
                true
            } else target in active || id in tokens
        }
    }
}
