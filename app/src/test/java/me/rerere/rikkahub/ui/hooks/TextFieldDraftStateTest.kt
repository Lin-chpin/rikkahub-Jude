package me.rerere.rikkahub.ui.hooks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextFieldDraftStateTest {
    @Test
    fun `typing stays local until commit`() {
        val commits = mutableListOf<String>()
        val state = TextFieldDraftState("old") { value ->
            commits += value
            true
        }

        state.updateValue("new")

        assertTrue(commits.isEmpty())
        assertTrue(state.commit())
        assertEquals(listOf("new"), commits)
    }

    @Test
    fun `rejected draft restores last committed value on blur`() {
        val state = TextFieldDraftState("3") { false }
        state.updateValue("invalid")
        state.updateFocus(false)

        assertEquals("3", state.value)
    }

    @Test
    fun `external value replaces draft only while unfocused`() {
        val state = TextFieldDraftState("first") { true }
        state.updateFocus(true)
        state.updateValue("local")
        state.updateExternalValue("external")

        assertEquals("local", state.value)
        assertTrue(state.commit())
        state.updateFocus(false)
        state.updateExternalValue("external")
        assertEquals("external", state.value)
    }

    @Test
    fun `clearing focus commits the latest draft before save reads provider state`() {
        var internalProvider = "old"
        var savedProvider: String? = null
        val state = TextFieldDraftState("old") { value ->
            internalProvider = value
            true
        }
        state.updateFocus(true)
        state.updateValue("latest")

        me.rerere.rikkahub.ui.pages.setting.saveAfterClearingFocus(
            clearFocus = { state.updateFocus(false) },
            readValue = { internalProvider },
            save = { savedProvider = it },
        )

        assertEquals("latest", savedProvider)
    }
}
