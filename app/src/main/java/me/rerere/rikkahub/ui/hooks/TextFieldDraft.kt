package me.rerere.rikkahub.ui.hooks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

@Stable
class TextFieldDraftState internal constructor(
    initialValue: String,
    onCommit: (String) -> Boolean,
) {
    var value by mutableStateOf(initialValue)
        private set

    internal var committedValue: String = initialValue
        private set

    private var focused = false
    private var commitHandler = onCommit

    fun updateValue(value: String) {
        this.value = value
    }

    fun updateFocus(isFocused: Boolean) {
        focused = isFocused
        if (!isFocused && !commit()) value = committedValue
    }

    internal fun updateCommitHandler(onCommit: (String) -> Boolean) {
        commitHandler = onCommit
    }

    internal fun updateExternalValue(externalValue: String) {
        committedValue = externalValue
        if (!focused) value = externalValue
    }

    fun commit(): Boolean {
        if (value == committedValue) return true
        val accepted = commitHandler(value)
        if (accepted) committedValue = value
        return accepted
    }
}

/**
 * Text edits stay local while typing so each character does not rewrite global settings and recompose the app theme.
 */
@Composable
fun rememberTextFieldDraft(
    key: Any?,
    externalValue: String,
    onCommit: (String) -> Boolean,
    debounceMillis: Long = 650,
): TextFieldDraftState {
    val state = remember(key) { TextFieldDraftState(externalValue, onCommit) }
    SideEffect { state.updateCommitHandler(onCommit) }
    LaunchedEffect(state, externalValue) { state.updateExternalValue(externalValue) }
    LaunchedEffect(state, debounceMillis) {
        snapshotFlow { state.value }
            .distinctUntilChanged()
            .collectLatest { value ->
                if (value != state.committedValue) {
                    delay(debounceMillis)
                    if (value == state.value) state.commit()
                }
            }
    }
    DisposableEffect(state) {
        onDispose { state.commit() }
    }
    return state
}
