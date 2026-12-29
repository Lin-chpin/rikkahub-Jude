package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel

internal val LocalPromptDrafts = staticCompositionLocalOf<PromptDrafts> { error("Missing draft owner") }

// Only retain unsaved edits for this activity. Never replace a newer saved prompt on re-entry.
internal class PromptDrafts : ViewModel() {
    private val edits = mutableMapOf<String, Pair<String, String>>()

    fun restore(id: String, saved: String): String {
        val edit = edits[id] ?: return saved
        if (edit.first == saved) return edit.second
        edits.remove(id)
        return saved
    }

    fun leave(id: String, saved: String, value: String) {
        if (saved == value) edits.remove(id) else edits[id] = saved to value
    }

    fun clear(id: String) { edits.remove(id) }

    inner class Session(private val id: String, private var base: String) {
        val initial = restore(id, base)

        fun saved(value: String) {
            base = value
        }

        fun close(value: String) {
            // The observed store can change while this editor is open. Only our own save rebases it.
            leave(id, base, value)
        }
    }
}
