package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.uuid.Uuid

internal class MomentsOverlayReadState {
    private class ScopeState {
        var openCount = 0
        val viewedAt = MutableStateFlow(0L)
    }

    private val scopes = mutableMapOf<Uuid, ScopeState>()

    @Synchronized
    fun displayedThrough(scopeId: Uuid): StateFlow<Long> =
        scopes.getOrPut(scopeId, ::ScopeState).viewedAt

    @Synchronized
    fun changeVisibility(scopeId: Uuid, visible: Boolean): Long? {
        val state = scopes.getOrPut(scopeId, ::ScopeState)
        if (visible) {
            state.openCount++
            return null
        }
        if (state.openCount == 0) return null
        state.openCount--
        return state.viewedAt.value.takeIf { state.openCount == 0 && it > 0L }
    }

    @Synchronized
    fun recordDisplayed(scopeId: Uuid, displayedAt: Long) {
        val state = scopes[scopeId] ?: return
        if (state.openCount > 0 && displayedAt > state.viewedAt.value) {
            state.viewedAt.value = displayedAt
        }
    }

    @Synchronized
    fun isVisible(scopeId: Uuid): Boolean = (scopes[scopeId]?.openCount ?: 0) > 0

    @Synchronized
    fun hasViewed(scopeId: Uuid, writtenAt: Long): Boolean {
        val state = scopes[scopeId] ?: return false
        return state.openCount > 0 || state.viewedAt.value >= writtenAt
    }
}
