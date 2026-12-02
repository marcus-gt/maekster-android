package com.subtracks.ui.settings

import androidx.lifecycle.viewModelScope
import com.subtracks.R
import com.subtracks.UiMessage
import com.subtracks.data.model.MusicFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibrariesSettingsViewModelTest {
    @Test
    fun togglesTheActiveLibraryAndRefreshesSurfacesOnlyAfterACommit() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            var viewModel: LibrariesSettingsViewModel? = null
            try {
                val source = MutableStateFlow<Long?>(1L)
                val main = MusicFolder(1, "main", "Main", 0)
                val archive = MusicFolder(1, "archive", "Archive", 1)
                val other = MusicFolder(2, "main", "Other", 0)
                val firstFolders = MutableStateFlow(listOf(main, archive))
                val secondFolders = MutableStateFlow(listOf(other))
                val messages = mutableListOf<UiMessage>()
                val changes = mutableListOf<Triple<Long, String, Boolean>>()
                var refreshes = 0
                viewModel =
                    LibrariesSettingsViewModel(
                        activeSource = source,
                        activeSourceOnce = { source.value },
                        observeFolders = { if (it == 1L) firstFolders else secondFolders },
                        setEnabled = { id, folder, enabled ->
                            changes += Triple(id, folder, enabled)
                            if (folder == archive.id) {
                                firstFolders.value = listOf(main, archive.copy(enabled = enabled))
                                true
                            } else {
                                false
                            }
                        },
                        showMessage = { messages.add(it) },
                        refreshSurfaces = { refreshes++ },
                    )
                backgroundScope.launch(dispatcher) { viewModel.folders.collect {} }
                runCurrent()
                assertEquals(listOf(main, archive), viewModel.folders.value)

                viewModel.toggle(archive, false)
                runCurrent()
                assertEquals(listOf(main, archive.copy(enabled = false)), viewModel.folders.value)
                assertEquals(UiMessage(R.string.settings_libraries_hidden, listOf("Archive")), messages.single())
                assertEquals(1, refreshes)

                viewModel.toggle(main, false)
                runCurrent()
                assertEquals(UiMessage(R.string.settings_libraries_update_failed), messages.last())
                assertEquals(1, refreshes)

                viewModel.toggle(archive.copy(enabled = false), true)
                runCurrent()
                assertEquals(listOf(main, archive), viewModel.folders.value)
                assertEquals(UiMessage(R.string.settings_libraries_shown, listOf("Archive")), messages.last())
                assertEquals(2, refreshes)

                source.value = 2L
                viewModel.toggle(archive, false)
                runCurrent()
                assertEquals(listOf(other), viewModel.folders.value)
                assertEquals(listOf(Triple(1L, "archive", false), Triple(1L, "main", false), Triple(1L, "archive", true)), changes)
                assertEquals(3, messages.size)
                assertEquals(2, refreshes)
            } finally {
                viewModel?.viewModelScope?.cancel()
                runCurrent()
                Dispatchers.resetMain()
            }
        }
}
