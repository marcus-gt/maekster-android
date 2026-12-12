package com.subtracks.playback

import com.subtracks.data.musicassistant.CastQueueItem
import com.subtracks.data.musicassistant.MaPlaybackState
import com.subtracks.data.musicassistant.MaPlayer
import com.subtracks.data.musicassistant.MaPlayerQueue
import com.subtracks.data.musicassistant.MaRepeatMode

sealed interface PlaybackTarget {
    data object Phone : PlaybackTarget

    data class Speaker(
        val playerId: String,
    ) : PlaybackTarget
}

internal fun castPlaybackState(
    target: PlaybackTarget.Speaker,
    speaker: MaPlayer?,
    queue: MaPlayerQueue?,
    item: CastQueueItem?,
): PlaybackState {
    val name = speaker?.displayName ?: target.playerId
    if (speaker?.available != true || speaker.onOtherSource || queue?.queueId != speaker.queueId) {
        return PlaybackState(speakerName = name)
    }
    val current = item?.takeIf { it.queueItemId == queue.currentItem?.queueItemId }
    return PlaybackState(
        item =
            current?.let {
                QueueItem(
                    id = it.songId ?: it.queueItemId,
                    title = it.title,
                    artist = it.artists.joinToString(", ").ifEmpty { null },
                    album = it.album,
                    coverArtId = it.coverArtId,
                    durationMs = it.durationMs,
                    sourceId = it.sourceId,
                )
            },
        speakerName = name,
        durationMs = current?.durationMs ?: 0,
        isPlaying = queue.state == MaPlaybackState.Playing,
        position = queue.currentIndex?.toLong(),
        hasNext = queue.currentIndex?.let { it + 1 < queue.items || queue.repeatMode == MaRepeatMode.All } == true,
        hasPrevious = queue.currentIndex != null,
        shuffle = queue.shuffleEnabled,
        repeat =
            when (queue.repeatMode) {
                MaRepeatMode.All -> RepeatMode.All
                MaRepeatMode.One -> RepeatMode.One
                MaRepeatMode.Off, MaRepeatMode.Unknown -> RepeatMode.Off
            },
    )
}
