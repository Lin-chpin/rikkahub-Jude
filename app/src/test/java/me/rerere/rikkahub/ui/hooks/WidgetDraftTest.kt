package me.rerere.rikkahub.ui.hooks

import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetDraftTest {
    @Test
    fun replacesOnlyInsertedOptionAcrossSurroundingEdits() {
        val draft = WidgetDraft()
        assertEquals("A\nA", draft.fill("A", "A"))
        draft.observe("A\nA!")
        draft.observe("先 A\nA!")
        assertEquals("先 A\nB!", draft.fill("先 A\nA!", "B"))
        assertEquals("先 A\nC!", draft.fill("先 A\nB!", "C"))
    }

    @Test
    fun editedOrClearedOptionBecomesUserText() {
        val draft = WidgetDraft()
        assertEquals("apple", draft.fill("", "apple"))
        assertEquals("ample\npear", draft.fill("ample", "pear"))
        draft.observe("")
        assertEquals("pear\nbanana", draft.fill("pear", "banana"))
        draft.reset()
        assertEquals("pear\nbanana\nnext", draft.fill("pear\nbanana", "next"))
    }
}
