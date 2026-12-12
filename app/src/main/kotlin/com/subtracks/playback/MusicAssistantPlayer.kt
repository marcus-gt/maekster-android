package com.subtracks.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.subtracks.data.musicassistant.CastConnectionState
import com.subtracks.data.musicassistant.CastQueueItem
import com.subtracks.data.musicassistant.CastSession
import com.subtracks.data.musicassistant.MaPlaybackState
import com.subtracks.data.musicassistant.MaRepeatMode
import com.subtracks.data.musicassistant.MusicAssistantApi
import com.subtracks.data.musicassistant.MusicAssistantException
import com.subtracks.data.musicassistant.controllableVolume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
internal class MusicAssistantPlayer(
    looper: Looper,
    parentScope: CoroutineScope,
    private val cast: CastSession,
    private val target: StateFlow<PlaybackTarget>,
) : SimpleBasePlayer(looper) {
    private val scope = CoroutineScope(parentScope.coroutineContext + Job(parentScope.coroutineContext[Job]))
    private var neighbours: CastSession.SessionNeighbours? = null

    private val speakerId get() = (target.value as? PlaybackTarget.Speaker)?.playerId

    init {
        scope.launch {
            merge(
                target.map { Unit },
                cast.connection.map { Unit },
                cast.playerSnapshot.map { Unit },
                cast.queue.map { Unit },
                cast.currentItem.map { Unit },
                cast.clock.map { Unit },
            ).collect { invalidateState() }
        }
        scope.launch {
            cast.sessionNeighbours().collect {
                neighbours = it
                invalidateState()
            }
        }
    }

    override fun getState(): State {
        val speakers = cast.playerSnapshot.value
        val speaker = speakers[speakerId]
        val queue = cast.queue.value?.takeIf { speaker?.available == true && !speaker.onOtherSource && it.queueId == speaker.queueId }
        val current = cast.currentItem.value?.takeIf { it.queueItemId == queue?.currentItem?.queueItemId }
        val nearby = neighbours?.takeIf { it.currentId == current?.queueItemId }
        val playlist = if (current == null) emptyList() else listOfNotNull(nearby?.previous, current, nearby?.next)
        val volume = volumeRoute()
        val commands =
            Player.Commands.Builder().addAll(
                COMMAND_RELEASE,
                COMMAND_GET_CURRENT_MEDIA_ITEM,
                COMMAND_GET_TIMELINE,
                COMMAND_GET_METADATA,
                COMMAND_GET_DEVICE_VOLUME,
            )
        if (current != null && queue != null) {
            commands.addAll(COMMAND_PLAY_PAUSE, COMMAND_SEEK_TO_PREVIOUS)
            if (current.durationMs?.let { it > 0 } == true) commands.add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            if (nearby?.previous != null) commands.add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            if (queue.currentIndex?.let { it + 1 < queue.items || queue.repeatMode == MaRepeatMode.All } == true) {
                commands.addAll(COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            }
        }
        if (volume != null) commands.addAll(COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS)
        val playing = current != null && queue?.state == MaPlaybackState.Playing
        val ready = playing || (current != null && queue?.state == MaPlaybackState.Paused)
        val clock = cast.clock.value
        val repeatSingleItem = queue?.items == 1 && queue.repeatMode == MaRepeatMode.All
        return State
            .Builder()
            .setAvailableCommands(commands.build())
            .setDeviceInfo(REMOTE_DEVICE)
            .setDeviceVolume(volume?.level ?: 0)
            .setIsDeviceMuted(speakers[volume?.playerId]?.volumeMuted == true)
            .setPlaylist(playlist.map(::mediaItem))
            .setCurrentMediaItemIndex(if (nearby?.previous == null) 0 else 1)
            .setPlaybackState(if (ready) Player.STATE_READY else Player.STATE_IDLE)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            .setRepeatMode(if (repeatSingleItem) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF)
            .setContentPositionMs(if (current == null) PositionSupplier.ZERO else PositionSupplier { cast.positionMs(clock) })
            .build()
    }

    private fun mediaItem(item: CastQueueItem): MediaItemData {
        val metadata =
            MediaMetadata
                .Builder()
                .setTitle(item.title)
                .setArtist(item.artists.joinToString(", ").ifEmpty { null })
                .setAlbumTitle(item.album)
                .setDurationMs(item.durationMs)
                .setArtworkUri(item.coverArtId?.let { CoverArtArtwork.uri(it, item.sourceId) })
                .build()
        return MediaItemData
            .Builder(item.queueItemId)
            .setMediaItem(
                MediaItem
                    .Builder()
                    .setMediaId(item.queueItemId)
                    .setMediaMetadata(metadata)
                    .build(),
            ).setDurationUs(item.durationMs?.times(1_000) ?: C.TIME_UNSET)
            .setIsSeekable(item.durationMs?.let { it > 0 } == true)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean) =
        transport { queue ->
            if (playWhenReady) resume(queue) else pause(queue)
        }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ) = transport { queue ->
        when (seekCommand) {
            COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> next(queue)
            COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> previous(queue)
            COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM -> seek(queue, (positionMs / 1_000).coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            else -> Unit
        }
    }

    private fun transport(command: suspend MusicAssistantApi.(String) -> Unit) =
        Futures.immediateVoidFuture().also {
            val speaker = speakerId ?: return@also
            scope.launch {
                try {
                    cast.commandQueue(speaker) { queue, _ -> command(queue) }
                } catch (_: MusicAssistantException) {
                    // The next server event or reconnect supplies the authoritative state.
                }
            }
        }

    private data class VolumeRoute(
        val playerId: String,
        val group: Boolean,
        val level: Int,
    )

    private fun volumeRoute(): VolumeRoute? {
        if (cast.connection.value != CastConnectionState.Connected) return null
        val players = cast.playerSnapshot.value
        val speaker = players[speakerId]?.takeIf { it.available } ?: return null
        val leader = players[speaker.queueId] ?: return null
        val group = leader.groupMembers.size > 1
        return leader.controllableVolume(group)?.let { VolumeRoute(leader.playerId, group, it) }
    }

    override fun handleSetDeviceVolume(
        deviceVolume: Int,
        flags: Int,
    ) = changeVolume { deviceVolume }

    override fun handleIncreaseDeviceVolume(flags: Int) = changeVolume { it + VOLUME_STEP }

    override fun handleDecreaseDeviceVolume(flags: Int) = changeVolume { it - VOLUME_STEP }

    private fun changeVolume(level: (Int) -> Int) =
        Futures.immediateVoidFuture().also {
            val route = volumeRoute() ?: return@also
            cast.speakerControls.volume(route.playerId, route.group, level(route.level).coerceIn(0, 100), finished = true)
        }

    override fun handleSetDeviceMuted(
        muted: Boolean,
        flags: Int,
    ) = Futures.immediateVoidFuture().also {
        val route = volumeRoute() ?: return@also
        if (!route.group) cast.speakerControls.mute(route.playerId, muted)
    }

    override fun handleRelease() = Futures.immediateVoidFuture().also { scope.cancel() }

    private companion object {
        val REMOTE_DEVICE =
            DeviceInfo
                .Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
                .setMinVolume(0)
                .setMaxVolume(100)
                .build()
        const val VOLUME_STEP = 2
    }
}
