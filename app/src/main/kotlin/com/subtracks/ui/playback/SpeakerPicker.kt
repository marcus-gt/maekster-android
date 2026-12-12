package com.subtracks.ui.playback

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.subtracks.R
import com.subtracks.data.musicassistant.CastSpeakerControls
import com.subtracks.data.musicassistant.MaPlaybackState
import com.subtracks.data.musicassistant.MaPlayer
import com.subtracks.data.musicassistant.canTakeGroupMembers
import com.subtracks.playback.PlaybackTarget

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SpeakerPicker(
    phoneOutput: String?,
    openSystemOutput: (() -> Unit)?,
    players: List<MaPlayer>,
    target: PlaybackTarget,
    onSelect: (PlaybackTarget) -> Unit,
    onDismiss: () -> Unit,
    colors: ColorScheme = MaterialTheme.colorScheme,
    onStopCasting: (() -> Unit)? = null,
    controls: CastSpeakerControls? = null,
    hasCastQueue: Boolean = false,
    preferredGroupLeader: String? = null,
    onGroupTransfer: ((PlaybackTarget.Speaker, Boolean) -> Unit)? = null,
) {
    var destinationId by remember(target) { mutableStateOf<String?>(null) }
    val activeGroup = speakerGroup(players, target)
    MaterialTheme(colorScheme = colors) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            val destination = players.firstOrNull { it.playerId == destinationId && it.available }
            if (destination != null && activeGroup != null && onGroupTransfer != null) {
                val speaker = PlaybackTarget.Speaker(destination.playerId)
                val members = activeGroup.groupMembers - activeGroup.playerId - destination.playerId
                Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
                    Text(
                        stringResource(R.string.cast_move_to_speaker, destination.displayName),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (destination.canTakeGroupMembers(members, preferredGroupLeader)) {
                        TextButton(onClick = { onGroupTransfer(speaker, true) }) {
                            Text(stringResource(R.string.cast_move_with_group_members))
                        }
                    }
                    TextButton(onClick = { onGroupTransfer(speaker, false) }) {
                        Text(stringResource(R.string.cast_move_and_separate_group))
                    }
                    TextButton(onClick = { destinationId = null }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
                return@ModalBottomSheet
            }
            Text(
                stringResource(R.string.cast_play_on),
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleLarge,
            )
            LazyColumn {
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.cast_this_phone)) },
                        supportingContent = { Text(phoneOutput ?: stringResource(R.string.cast_phone_speaker)) },
                        leadingContent = { RadioButton(selected = target == PlaybackTarget.Phone, onClick = null) },
                        trailingContent =
                            openSystemOutput?.let { open ->
                                { TextButton(onClick = open) { Text(stringResource(R.string.change_audio_output)) } }
                            },
                        modifier = Modifier.clickable { onSelect(PlaybackTarget.Phone) },
                        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                    )
                }
                if (target is PlaybackTarget.Speaker && onStopCasting != null) {
                    item {
                        TextButton(onClick = onStopCasting, modifier = Modifier.padding(horizontal = 16.dp)) {
                            Text(stringResource(R.string.cast_stop_casting))
                        }
                    }
                }
                if (controls != null && activeGroup != null) {
                    item(key = "group-volume:${activeGroup.playerId}") {
                        SpeakerVolume(
                            activeGroup,
                            controls,
                            group = true,
                            modifier = Modifier.padding(horizontal = 24.dp),
                        )
                    }
                }
                items(players, key = MaPlayer::playerId) { player ->
                    val speaker = PlaybackTarget.Speaker(player.playerId)
                    Column {
                        ListItem(
                            headlineContent = { Text(player.displayName) },
                            supportingContent = { Text(speakerStatus(player)) },
                            leadingContent = { RadioButton(selected = target == speaker, onClick = null) },
                            modifier =
                                Modifier.clickable(enabled = player.available) {
                                    if (hasCastQueue && onGroupTransfer != null && activeGroup != null &&
                                        !activeGroup.onOtherSource && player.playerId != activeGroup.playerId &&
                                        speaker != target &&
                                        (activeGroup.groupMembers - activeGroup.playerId - player.playerId).isNotEmpty()
                                    ) {
                                        destinationId = player.playerId
                                    } else {
                                        onSelect(speaker)
                                    }
                                },
                            colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                        )
                        if (controls != null) {
                            SpeakerVolume(player, controls, modifier = Modifier.padding(horizontal = 24.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun speakerStatus(player: MaPlayer): String =
    when {
        !player.available -> {
            stringResource(R.string.cast_speaker_unavailable)
        }

        player.onOtherSource -> {
            stringResource(
                R.string.cast_speaker_input_in_use,
                player.currentMedia?.title ?: player.activeSource.orEmpty(),
            )
        }

        player.playbackState == MaPlaybackState.Playing -> {
            val title = player.currentMedia?.title
            if (title.isNullOrBlank()) {
                stringResource(
                    R.string.cast_speaker_playing,
                )
            } else {
                stringResource(R.string.cast_speaker_playing_title, title)
            }
        }

        player.playbackState == MaPlaybackState.Paused -> {
            stringResource(R.string.cast_speaker_paused)
        }

        else -> {
            stringResource(R.string.cast_speaker_idle)
        }
    }
