package com.subtracks.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.subtracks.R
import com.subtracks.data.musicassistant.MusicAssistantApi
import com.subtracks.data.musicassistant.MusicAssistantSettingsRepository
import com.subtracks.data.musicassistant.MusicAssistantSettingsState
import com.subtracks.data.musicassistant.MusicAssistantTestResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

data class MusicAssistantForm(
    val busy: Boolean = false,
    val result: MusicAssistantTestResult? = null,
)

class MusicAssistantSettingsViewModel(
    private val repository: MusicAssistantSettingsRepository,
) : ViewModel() {
    val state =
        repository.state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MusicAssistantSettingsState())

    private val _form = MutableStateFlow(MusicAssistantForm())
    val form = _form.asStateFlow()

    fun testConnection(
        sourceId: Long,
        url: String,
        token: String,
    ) = update { repository.testConnection(sourceId, url, token) }

    fun setEnabled(enabled: Boolean) =
        update {
            repository.setEnabled(enabled)
            null
        }

    fun disconnect() =
        update {
            repository.disconnect()
            null
        }

    fun clearResult() {
        if (!_form.value.busy) _form.value = MusicAssistantForm()
    }

    private fun update(operation: suspend () -> MusicAssistantTestResult?) {
        if (_form.value.busy) return
        _form.value = MusicAssistantForm(busy = true)
        viewModelScope.launch {
            var result: MusicAssistantTestResult? = null
            try {
                result = operation()
            } finally {
                _form.value = MusicAssistantForm(result = result)
            }
        }
    }
}

@Composable
fun MusicAssistantSettingsRoute(
    activeSourceId: Long?,
    onDismiss: () -> Unit,
    viewModel: MusicAssistantSettingsViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val form by viewModel.form.collectAsStateWithLifecycle()
    LaunchedEffect(activeSourceId) { viewModel.clearResult() }
    MusicAssistantSettingsDialog(
        state = state,
        form = form,
        activeSourceId = activeSourceId,
        onEnabledChange = viewModel::setEnabled,
        onTest = viewModel::testConnection,
        onDisconnect = viewModel::disconnect,
        onDismiss = onDismiss,
    )
}

@Composable
fun MusicAssistantSettingsDialog(
    state: MusicAssistantSettingsState,
    form: MusicAssistantForm,
    activeSourceId: Long?,
    onEnabledChange: (Boolean) -> Unit,
    onTest: (Long, String, String) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    var url by remember(state.url, activeSourceId) { mutableStateOf(state.url) }
    var token by remember(state.enabled, activeSourceId) { mutableStateOf("") }
    val connected = (form.result as? MusicAssistantTestResult.Success)?.connection
    val failure = form.result as? MusicAssistantTestResult.Failure
    val bound = state.sourceId != null && state.sourceId == activeSourceId
    val needsToken = (bound && state.needsToken) || failure == MusicAssistantTestResult.Failure.NeedsToken
    val canReuseToken = bound && !needsToken && url.trim() == state.url
    LaunchedEffect(connected) {
        if (connected != null) token = ""
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.music_assistant_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag("musicAssistantEnabled")
                            .toggleable(
                                value = state.enabled,
                                enabled = !form.busy,
                                role = Role.Switch,
                                onValueChange = onEnabledChange,
                            ),
                ) {
                    Text(stringResource(R.string.music_assistant_enabled), modifier = Modifier.weight(1f))
                    Switch(checked = state.enabled, onCheckedChange = null, enabled = !form.busy)
                }
                if (state.enabled) {
                    if (activeSourceId == null) {
                        Text(stringResource(R.string.music_assistant_no_source))
                    } else if (state.sourceId != null && !bound) {
                        Text(stringResource(R.string.music_assistant_other_source))
                    }
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text(stringResource(R.string.music_assistant_url)) },
                        singleLine = true,
                        enabled = !form.busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth().testTag("musicAssistantUrl"),
                    )
                    OutlinedTextField(
                        value = token,
                        onValueChange = { token = it },
                        label = { Text(stringResource(R.string.music_assistant_token)) },
                        singleLine = true,
                        enabled = !form.busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().testTag("musicAssistantToken"),
                    )
                    Text(stringResource(R.string.music_assistant_token_hint), style = MaterialTheme.typography.bodySmall)
                    if (needsToken) {
                        Text(stringResource(R.string.music_assistant_needs_token), color = MaterialTheme.colorScheme.error)
                    }
                    if (failure != null && failure != MusicAssistantTestResult.Failure.NeedsToken) {
                        Text(stringResource(failureText(failure)), color = MaterialTheme.colorScheme.error)
                    } else if (connected != null) {
                        MusicAssistantConnectionDetails(connected)
                    } else if (bound && !needsToken && state.username != null) {
                        Text(stringResource(R.string.music_assistant_saved_user, state.username))
                    }
                    TextButton(
                        onClick = { activeSourceId?.let { onTest(it, url, token) } },
                        enabled = activeSourceId != null && url.isNotBlank() && (token.isNotBlank() || canReuseToken) && !form.busy,
                    ) {
                        Text(stringResource(if (form.busy) R.string.music_assistant_testing else R.string.music_assistant_test))
                    }
                }
                if (state.sourceId != null) {
                    TextButton(onClick = onDisconnect, enabled = !form.busy) {
                        Text(stringResource(R.string.music_assistant_disconnect))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_done)) } },
    )
}

@Composable
private fun MusicAssistantConnectionDetails(connection: com.subtracks.data.musicassistant.MaConnectionState.Connected) {
    val unknown = stringResource(R.string.music_assistant_unknown)
    val server = connection.server
    val expected = MusicAssistantApi.EXPECTED_SCHEMA_VERSION
    Text(stringResource(R.string.music_assistant_connected_server, server.name ?: unknown, server.serverVersion ?: unknown))
    Text(stringResource(R.string.music_assistant_connected_user, connection.user?.username ?: unknown, connection.user?.role ?: unknown))
    if (server.schemaVersion != expected) {
        Text(stringResource(R.string.music_assistant_schema_note, server.schemaVersion?.toString() ?: unknown, expected))
    }
}

private fun failureText(failure: MusicAssistantTestResult.Failure): Int =
    when (failure) {
        MusicAssistantTestResult.Failure.NeedsToken -> R.string.music_assistant_needs_token
        MusicAssistantTestResult.Failure.InvalidAddress -> R.string.music_assistant_invalid_url
        MusicAssistantTestResult.Failure.Unreachable -> R.string.music_assistant_unreachable
        MusicAssistantTestResult.Failure.SaveFailed -> R.string.music_assistant_save_failed
        MusicAssistantTestResult.Failure.Unavailable -> R.string.music_assistant_other_source
        MusicAssistantTestResult.Failure.Offline -> R.string.music_assistant_offline
    }
