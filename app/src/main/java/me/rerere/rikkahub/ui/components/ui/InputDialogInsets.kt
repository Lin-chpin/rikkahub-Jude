package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties

internal val InputDialogProperties = DialogProperties(
    decorFitsSystemWindows = false,
)

internal fun Modifier.inputDialogInsets(): Modifier = safeDrawingPadding()
