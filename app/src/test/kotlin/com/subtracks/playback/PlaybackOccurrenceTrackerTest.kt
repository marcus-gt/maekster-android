package com.subtracks.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.FlagSet
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PlaybackOccurrenceTrackerTest {
    private val plays = mutableListOf<PlaybackOccurrence>()
    private val tracker = PlaybackOccurrenceTracker({ 42L }, plays::add)
    private val item = MediaItem.Builder().setMediaId("song").build()
    private var position = 0L
    private var playing = true
    private var simulatedState = Player.STATE_READY
    private val player =
        object : SimpleBasePlayer(Looper.getMainLooper()) {
            fun refresh() = invalidateState()

            override fun getState(): State =
                State
                    .Builder()
                    .setPlaylist(listOf(MediaItemData.Builder("entry").setMediaItem(item).build()))
                    .setPlaybackState(simulatedState)
                    .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                    .setContentPositionMs(position)
                    .build()
        }

    @Test
    fun restoredPositionOnlyCountsProgressAndThirtySecondsQualifies() {
        position = 90_000L
        playSeconds(29)
        tracker.finish()
        assertEquals(emptyList<PlaybackOccurrence>(), plays)

        playSeconds(30)
        tracker.finish()
        assertEquals(listOf(PlaybackOccurrence(item, 42L, 30_000L)), plays)
    }

    @Test
    fun pausesBufferingAndSeeksBreakContinuityWithoutDiscardingProgress() {
        playSeconds(10)
        playing = false
        simulatedState = Player.STATE_BUFFERING
        events(Player.EVENT_IS_PLAYING_CHANGED)
        position += 1_000L
        sample()
        simulatedState = Player.STATE_READY
        playing = true
        events(Player.EVENT_IS_PLAYING_CHANGED)
        playSeconds(10)

        seekBy(1_000L)
        seekBy(60_000L)
        seekBy(-55_000L)
        position += 3_000L
        sample()
        playSeconds(10)
        tracker.finish()

        assertEquals(listOf(30_000L), plays.map { it.listenedMs })
    }

    @Test
    fun transitionsAndRepeatOneSeparateOccurrencesWithIdenticalMediaIds() {
        playSeconds(29)
        transition()
        playSeconds(30)
        transition()
        playSeconds(31)
        simulatedState = Player.STATE_ENDED
        events(Player.EVENT_PLAYBACK_STATE_CHANGED)
        tracker.finish()
        simulatedState = Player.STATE_IDLE
        events(Player.EVENT_PLAYBACK_STATE_CHANGED)

        assertEquals(listOf(30_000L, 31_000L, 31_000L), plays.map { it.listenedMs })
        assertEquals(listOf(item, item, item), plays.map { it.mediaItem })
    }

    private fun playSeconds(seconds: Int) {
        sample()
        repeat(seconds) {
            position += 1_000L
            sample()
        }
    }

    private fun transition() {
        discontinuity(position + 1_000L, 0, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        events(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_MEDIA_ITEM_TRANSITION)
    }

    private fun seekBy(delta: Long) {
        discontinuity(position, position + delta, Player.DISCONTINUITY_REASON_SEEK)
        events(Player.EVENT_POSITION_DISCONTINUITY)
    }

    private fun discontinuity(
        oldPosition: Long,
        newPosition: Long,
        reason: Int,
    ) {
        tracker.onPositionDiscontinuity(positionInfo(oldPosition), positionInfo(newPosition), reason)
        position = newPosition
    }

    private fun positionInfo(at: Long) = Player.PositionInfo(null, 0, item, null, 0, at, at, -1, -1)

    private fun sample() {
        player.refresh()
        tracker.sample(player)
    }

    private fun events(vararg flags: Int) {
        player.refresh()
        tracker.onEvents(player, Player.Events(FlagSet.Builder().addAll(*flags).build()))
    }
}
