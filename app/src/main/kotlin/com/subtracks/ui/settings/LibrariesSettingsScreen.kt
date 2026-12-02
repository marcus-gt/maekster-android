package com.subtracks.ui.settings

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.subtracks.R
import com.subtracks.data.model.MusicFolder
import org.koin.compose.viewmodel.koinViewModel

@Composable
internal fun LibrariesSettingsRoute(
    onBack: () -> Unit,
    viewModel: LibrariesSettingsViewModel = koinViewModel(),
) {
    val folders by viewModel.folders.collectAsStateWithLifecycle()
    LibrariesSettingsScreen(folders, viewModel::toggle, onBack)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibrariesSettingsScreen(
    folders: List<MusicFolder>,
    onToggle: (MusicFolder, Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val lastEnabled = folders.singleOrNull { it.enabled }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_libraries_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.navigation_back))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(modifier = Modifier.padding(padding).fillMaxSize()) {
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_libraries_retained)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
            items(folders, key = { it.id }) { folder ->
                val canToggle = folder != lastEnabled
                ListItem(
                    headlineContent = { Text(folder.name) },
                    supportingContent =
                        if (canToggle) {
                            null
                        } else {
                            { Text(stringResource(R.string.settings_libraries_last_enabled)) }
                        },
                    trailingContent = { Switch(checked = folder.enabled, onCheckedChange = null, enabled = canToggle) },
                    modifier =
                        Modifier.toggleable(
                            value = folder.enabled,
                            enabled = canToggle,
                            role = Role.Switch,
                            onValueChange = { onToggle(folder, it) },
                        ),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
        }
    }
}
