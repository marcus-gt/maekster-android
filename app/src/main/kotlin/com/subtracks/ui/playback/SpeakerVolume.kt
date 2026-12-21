package com.subtracks.ui.playback

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.subtracks.R
import com.subtracks.data.musicassistant.CastSpeakerControls
import com.subtracks.data.musicassistant.MaPlayer
import com.subtracks.data.musicassistant.controllableVolume
import com.subtracks.playback.PlaybackTarget
import kotlin.math.roundToInt

internal fun speakerGroup(
    players: List<MaPlayer>,
    target: PlaybackTarget,
): MaPlayer? {
    val player = players.firstOrNull { it.playerId == (target as? PlaybackTarget.Speaker)?.playerId }
    return players.firstOrNull { it.playerId == player?.queueId && it.groupMembers.size > 1 }
}

@Composable
internal fun SpeakerVolume(
    player: MaPlayer,
    controls: CastSpeakerControls,
    modifier: Modifier = Modifier,
    group: Boolean = false,
    showMute: Boolean = true,
) {
    val level = player.controllableVolume(group)
    val muted = player.volumeMuted?.takeIf { showMute && player.available && player.supportsMute && !group }
    if (level == null && muted == null) return

    Column(modifier.fillMaxWidth()) {
        if (group) Text(stringResource(R.string.cast_group_volume))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (level != null) {
                val label =
                    if (group) {
                        stringResource(R.string.cast_group_volume)
                    } else {
                        stringResource(R.string.cast_speaker_volume, player.displayName)
                    }
                var dragged by remember(player.playerId, group) { mutableStateOf<Float?>(null) }
                Slider(
                    value = dragged ?: level.toFloat(),
                    onValueChange = {
                        dragged = it
                        controls.volume(player.playerId, group, it.roundToInt(), finished = false)
                    },
                    onValueChangeFinished = {
                        dragged?.let { controls.volume(player.playerId, group, it.roundToInt(), finished = true) }
                        dragged = null
                    },
                    valueRange = 0f..100f,
                    modifier = Modifier.weight(1f).semantics { contentDescription = label },
                )
            }
            if (muted != null) {
                val label = stringResource(R.string.cast_speaker_muted, player.displayName)
                Checkbox(
                    checked = muted,
                    onCheckedChange = { controls.mute(player.playerId, it) },
                    modifier = Modifier.semantics { contentDescription = label },
                )
                if (level == null) Text(label)
            }
        }
    }
}
