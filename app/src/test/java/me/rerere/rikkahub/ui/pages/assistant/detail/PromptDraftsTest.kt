package me.rerere.rikkahub.ui.pages.assistant.detail

import org.junit.Assert.assertEquals
import org.junit.Test

class PromptDraftsTest {
    @Test fun editsKeepTheirOriginalBaseUntilThisEditorSaves() {
        val drafts = PromptDrafts()
        val stale = drafts.Session("a", "old")
        stale.close("unsaved")
        val active = drafts.Session("a", "external change")
        assertEquals("external change", active.initial)
        active.saved("my save")
        active.close("continued editing")
        assertEquals("continued editing", drafts.Session("a", "my save").initial)
    }

    @Test fun removedTagFiltersCannotHideTheListAfterReturning() {
        val selected = setOf("a", "b")
        fun restored(available: List<String>, loading: Boolean = false) =
            me.rerere.rikkahub.ui.pages.assistant.availableAssistantTags(selected, available, loading)
        assertEquals(selected, restored(emptyList(), true))
        assertEquals(setOf("b"), restored(listOf("b", "c")))
        assertEquals(emptySet<String>(), restored(emptyList()))
    }

    @Test fun isolatesAssistantsAndDropsObsoleteEdits() {
        val drafts = PromptDrafts()
        drafts.leave("a", "base", "")
        assertEquals("", drafts.restore("a", "base"))
        assertEquals("base", drafts.restore("b", "base"))
        assertEquals("new", drafts.restore("a", "new"))
        assertEquals("base", drafts.restore("a", "base"))
        drafts.leave("a", "saved", "draft")
        drafts.leave("a", "saved", "saved")
        assertEquals("saved", drafts.restore("a", "saved"))
    }
}
