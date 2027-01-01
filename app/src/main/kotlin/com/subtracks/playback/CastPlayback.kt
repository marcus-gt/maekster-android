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

internal fun Map<String, MaPlayer>.castingQueue(
    playerId: String?,
    queue: MaPlayerQueue?,
): MaPlayerQueue? {
    val speaker = get(playerId)?.takeIf { it.available } ?: return null
    val leader = get(speaker.queueId)?.takeIf { it.available && !it.onOtherSource } ?: return null
    if (speaker.onOtherSource && speaker.activeSource != leader.playerId) return null
    return queue?.takeIf { it.queueId == leader.playerId }
}

/**
 * The speaker whose own input (TV, turntable) [playerId] is playing instead of MA's queue: the speaker itself, or the
 * leader it follows. Null when it plays MA's queue, including a follower whose input is its leader.
 */
internal fun Map<String, MaPlayer>.speakerOnInput(playerId: String?): MaPlayer? {
    val speaker = get(playerId)?.takeIf { it.available } ?: return null
    if (speaker.onOtherSource && speaker.activeSource != speaker.queueId) return speaker
    return get(speaker.queueId)?.takeIf { it.available && it.onOtherSource }
}

/** What a speaker on another input names it: the server's title ("TV"), else the source id. */
internal val MaPlayer.inputLabel: String get() = currentMedia?.title ?: activeSource.orEmpty()

internal fun castPlaybackState(
    target: PlaybackTarget.Speaker,
    players: Map<String, MaPlayer>,
    snapshot: MaPlayerQueue?,
    item: CastQueueItem?,
): PlaybackState {
    val name = players[target.playerId]?.displayName ?: target.playerId
    // On an input (TV) MA keeps the queue idle with its items, and play resumes it. Show that track, never as playing,
    // so Now Playing says what play brings back. castingQueue() stays strict: the media session and the automatic
    // pauses still treat the speaker as not casting.
    val onInput = players.speakerOnInput(target.playerId) != null
    val queue =
        players.castingQueue(target.playerId, snapshot)
            ?: snapshot?.takeIf { onInput && it.queueId == players[target.playerId]?.queueId }
            ?: return PlaybackState(speakerName = name)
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
        isPlaying = !onInput && queue.state == MaPlaybackState.Playing,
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
