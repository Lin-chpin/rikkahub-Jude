package me.rerere.rikkahub.ui.components.message

import androidx.compose.runtime.Composable
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import me.rerere.rikkahub.ui.theme.LocalDarkMode

@Composable
internal fun assistantMessageBubbleColor(): Color {
    return if (LocalDarkMode.current) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        Color(0xFFFFF7ED)
    }
}
