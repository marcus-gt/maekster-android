package com.subtracks.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.subtracks.R
import com.subtracks.UiMessage
import com.subtracks.data.model.MusicFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal class LibrariesSettingsViewModel(
    activeSource: Flow<Long?>,
    private val activeSourceOnce: suspend () -> Long?,
    observeFolders: (Long) -> Flow<List<MusicFolder>>,
    private val setEnabled: suspend (Long, String, Boolean) -> Boolean,
    private val showMessage: (UiMessage) -> Unit,
    private val refreshSurfaces: () -> Unit,
) : ViewModel() {
    @OptIn(ExperimentalCoroutinesApi::class)
    val folders =
        activeSource
            .flatMapLatest { sourceId ->
                if (sourceId == null) flowOf(emptyList()) else observeFolders(sourceId).onStart { emit(emptyList()) }
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())

    fun toggle(
        folder: MusicFolder,
        enabled: Boolean,
    ) {
        viewModelScope.launch {
            if (folder.sourceId != activeSourceOnce()) return@launch
            val changed =
                try {
                    setEnabled(folder.sourceId, folder.id, enabled)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            if (changed) {
                val message = if (enabled) R.string.settings_libraries_shown else R.string.settings_libraries_hidden
                showMessage(UiMessage(message, listOf(folder.name)))
                refreshSurfaces()
            } else {
                showMessage(UiMessage(R.string.settings_libraries_update_failed))
            }
        }
    }
}
