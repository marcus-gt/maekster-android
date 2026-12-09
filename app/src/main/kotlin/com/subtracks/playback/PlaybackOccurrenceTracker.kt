package com.subtracks.playback

import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

internal data class PlaybackOccurrence(
    val mediaItem: MediaItem,
    val startedAtMs: Long,
    val listenedMs: Long,
)

/** Call on the player's application thread. Sample regularly while the player is active. */
@OptIn(UnstableApi::class)
internal class PlaybackOccurrenceTracker(
    private val nowMs: () -> Long,
    private val onOccurrence: (PlaybackOccurrence) -> Unit,
    private val onStart: (MediaItem, Long) -> Unit = { _, _ -> },
) : Player.Listener {
    private var item: MediaItem? = null
    private var startedAtMs = 0L
    private var listenedMs = 0L
    private var lastPositionMs: Long? = null

    fun sample(player: Player) {
        if (!player.isPlaying || player.isCurrentMediaItemLive) {
            lastPositionMs = null
            return
        }
        val currentItem = player.currentMediaItem ?: return
        if (item == null) {
            item = currentItem
            startedAtMs = nowMs()
            onStart(currentItem, startedAtMs)
        }
        advanceTo(player.currentPosition)
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (lastPositionMs != null) advanceTo(oldPosition.positionMs)
        lastPositionMs = null
    }

    override fun onEvents(
        player: Player,
        events: Player.Events,
    ) {
        // Media3 batches the discontinuity and transition together. Capture the outgoing
        // position before baselining the new occurrence, even when both items have the same ID.
        val idle = player.playbackState == Player.STATE_IDLE
        val ended = player.playbackState == Player.STATE_ENDED
        val transitioned = events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)
        when {
            transitioned || idle -> finish()
            !player.isPlaying && lastPositionMs != null -> advanceTo(player.currentPosition)
        }
        when {
            ended -> finish()
            !idle -> sample(player)
        }
    }

    fun finish() {
        val occurrence = item?.let { PlaybackOccurrence(it, startedAtMs, listenedMs) }
        item = null
        listenedMs = 0
        lastPositionMs = null
        if (occurrence != null && occurrence.listenedMs >= MINIMUM_LISTENED_MS) onOccurrence(occurrence)
    }

    private fun advanceTo(positionMs: Long) {
        if (positionMs < 0) {
            lastPositionMs = null
            return
        }
        lastPositionMs?.let { previous ->
            val delta = positionMs - previous
            if (delta in 1..MAXIMUM_CONTINUOUS_DELTA_MS) listenedMs += delta
        }
        lastPositionMs = positionMs
    }

    private companion object {
        const val MINIMUM_LISTENED_MS = 30_000L
        const val MAXIMUM_CONTINUOUS_DELTA_MS = 2_000L
    }
}
