package com.subtracks.ui.playback

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.subtracks.R
import com.subtracks.data.musicassistant.CastSpeakerControls
import com.subtracks.data.musicassistant.GroupChange
import com.subtracks.data.musicassistant.MaPlaybackState
import com.subtracks.data.musicassistant.MaPlayer
import com.subtracks.data.musicassistant.canJoin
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
    groupChange: GroupChange? = null,
    onSetGrouped: ((String, Boolean) -> Unit)? = null,
    onRecoverGroup: ((String) -> Unit)? = null,
    castStatus: String? = null,
    selectingSpeaker: Boolean = false,
    speakerActionsEnabled: Boolean = true,
) {
    var destinationId by remember(target) { mutableStateOf<String?>(null) }
    val activeGroup = speakerGroup(players, target)
    val leader =
        (target as? PlaybackTarget.Speaker)?.let { selected ->
            players.firstOrNull { it.playerId == selected.playerId }?.let { player ->
                players.firstOrNull { it.playerId == player.queueId }
            }
        }
    val speakerRow: @Composable (MaPlayer) -> Unit = { player ->
        val speaker = PlaybackTarget.Speaker(player.playerId)
        val checked =
            target == speaker || player.playerId == leader?.playerId ||
                (leader != null && player.syncedTo == leader.playerId)
        val enabled = player.available && groupChange == null && !selectingSpeaker && speakerActionsEnabled
        Column {
            ListItem(
                headlineContent = { Text(player.displayName) },
                supportingContent = { Text(speakerStatus(player)) },
                leadingContent = { Checkbox(checked = checked, onCheckedChange = null, enabled = enabled) },
                modifier =
                    Modifier.toggleable(checked, enabled, Role.Checkbox) { include ->
                        when {
                            !include && activeGroup != null && onSetGrouped != null -> {
                                onSetGrouped(player.playerId, false)
                            }

                            !include -> {
                                onSelect(PlaybackTarget.Phone)
                            }

                            leader != null && onSetGrouped != null && player.canJoin(leader, preferredGroupLeader) -> {
                                onSetGrouped(player.playerId, true)
                            }

                            hasCastQueue && onGroupTransfer != null && activeGroup != null &&
                                !activeGroup.onOtherSource &&
                                (activeGroup.groupMembers - activeGroup.playerId - player.playerId).isNotEmpty() -> {
                                destinationId = player.playerId
                            }

                            else -> {
                                onSelect(speaker)
                            }
                        }
                    },
                colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
            )
            if (controls != null) {
                SpeakerVolume(
                    player,
                    controls,
                    modifier = Modifier.padding(start = 56.dp, end = 24.dp),
                    showMute = false,
                )
            }
        }
    }
    MaterialTheme(colorScheme = colors) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            val destination = players.firstOrNull { it.playerId == destinationId && it.available }
            if (destination != null && activeGroup != null && onGroupTransfer != null && groupChange == null) {
                val speaker = PlaybackTarget.Speaker(destination.playerId)
                val members = activeGroup.groupMembers - activeGroup.playerId - destination.playerId
                Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
                    Text(
                        stringResource(R.string.cast_move_to_speaker, destination.displayName),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (destination.canTakeGroupMembers(members, preferredGroupLeader)) {
                        TextButton(onClick = {
                            destinationId = null
                            onGroupTransfer(speaker, true)
                        }) {
                            Text(stringResource(R.string.cast_move_with_group_members))
                        }
                    }
                    TextButton(onClick = {
                        destinationId = null
                        onGroupTransfer(speaker, false)
                    }) {
                        Text(stringResource(R.string.cast_move_and_separate_group))
                    }
                    TextButton(onClick = { destinationId = null }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
                return@ModalBottomSheet
            }
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 24.dp, end = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.cast_play_on), style = MaterialTheme.typography.titleLarge)
                if (target is PlaybackTarget.Speaker && onStopCasting != null) {
                    TextButton(onClick = onStopCasting) { Text(stringResource(R.string.cast_stop_casting)) }
                }
            }
            LazyColumn {
                if (castStatus != null) {
                    item {
                        Text(castStatus, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
                    }
                }
                item {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.cast_this_phone)) },
                        supportingContent = { Text(phoneOutput ?: stringResource(R.string.cast_phone_speaker)) },
                        leadingContent = { RadioButton(selected = target == PlaybackTarget.Phone, onClick = null) },
                        trailingContent =
                            openSystemOutput?.let { open ->
                                { TextButton(onClick = open) { Text(stringResource(R.string.change_audio_output)) } }
                            },
                        modifier =
                            Modifier.clickable(
                                enabled = groupChange == null && !selectingSpeaker,
                            ) { onSelect(PlaybackTarget.Phone) },
                        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                    )
                }
                if (groupChange != null) {
                    item {
                        val name = players.firstOrNull { it.playerId == groupChange.speakerId }?.displayName ?: groupChange.speakerId
                        if (groupChange.recovery) {
                            Column(Modifier.padding(horizontal = 24.dp)) {
                                Text(stringResource(R.string.cast_group_timeout))
                                TextButton(
                                    onClick = { onRecoverGroup?.invoke(groupChange.speakerId) },
                                    enabled = onRecoverGroup != null,
                                ) { Text(stringResource(R.string.cast_group_recover, name)) }
                            }
                        } else {
                            val label = stringResource(R.string.cast_group_updating, name)
                            ListItem(
                                headlineContent = { Text(label) },
                                leadingContent = {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(24.dp).semantics { contentDescription = label },
                                    )
                                },
                                colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                            )
                        }
                    }
                }
                items(players, key = MaPlayer::playerId) { player ->
                    speakerRow(player)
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
