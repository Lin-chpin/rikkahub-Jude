package me.rerere.rikkahub.data.event

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AppStartupNotice(
    val id: String,
    val title: String,
    val message: String,
    val actionLabel: String? = null,
    val dismissLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val onDismiss: (() -> Unit)? = null,
)

/** Holds a single pending startup/runtime notice displayed once the user enters the app. */
object AppStartupNoticeRegistry {
    private val mutableNotice = MutableStateFlow<AppStartupNotice?>(null)
    val notice: StateFlow<AppStartupNotice?> = mutableNotice.asStateFlow()

    fun show(notice: AppStartupNotice) {
        mutableNotice.value = notice
    }

    fun clear(id: String? = null) {
        val current = mutableNotice.value ?: return
        if (id == null || current.id == id) {
            mutableNotice.value = null
        }
    }
}
