package me.rerere.rikkahub.ui.components.ui

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import java.util.WeakHashMap

// Compose effects run on the UI thread. Dialogs and the activity own different views.
private val screenOnRequests = WeakHashMap<View, Int>()

@Composable
fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        screenOnRequests[view] = (screenOnRequests[view] ?: 0) + 1
        view.keepScreenOn = true
        onDispose {
            val remaining = screenOnRequests.getValue(view) - 1
            if (remaining == 0) {
                screenOnRequests.remove(view)
                view.keepScreenOn = false
            } else {
                screenOnRequests[view] = remaining
            }
        }
    }
}
