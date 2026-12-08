package me.rerere.rikkahub.ui.pages.setting

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.AssistantReferenceAlreadyBound
import me.rerere.rikkahub.data.datastore.AssistantReferenceUnavailable
import me.rerere.rikkahub.data.datastore.ImageReferenceStore

internal class SettingImageReferenceVM(private val store: ImageReferenceStore) : ViewModel() {
    val settings = store.settings
    private val _error = MutableStateFlow<Int?>(null)
    val error = _error.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    fun showAlreadyBound() {
        _error.value = R.string.image_reference_already_bound
    }

    suspend fun previewPath(path: String): String? = store.previewPath(path)

    fun dismissError() {
        _error.value = null
    }

    fun setEnabled(enabled: Boolean) = mutate { store.setEnabled(enabled) }
    fun setSlotEnabled(id: String?, enabled: Boolean) = mutate { store.setSlotEnabled(id, enabled) }
    fun save(uri: Uri, id: String?, replacing: Boolean) = mutate { store.save(uri, id, replacing) }
    fun delete(id: String?) = mutate { store.delete(id) }

    private fun mutate(action: suspend () -> Unit) {
        if (!_busy.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: AssistantReferenceAlreadyBound) {
                showAlreadyBound()
            } catch (_: AssistantReferenceUnavailable) {
                _error.value = R.string.image_reference_assistant_unavailable
            } catch (_: Exception) {
                _error.value = R.string.image_reference_update_failed
            } finally {
                _busy.value = false
            }
        }
    }
}
