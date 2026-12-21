package com.subtracks.ui.playback

import com.subtracks.data.musicassistant.CAST_UI_TRANSITION_MS
import com.subtracks.data.musicassistant.CastConnectionState
import com.subtracks.playback.PlaybackState
import com.subtracks.playback.QueueItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingPresentationTest {
    @Test
    fun keepsTheTrackAndPositionUntilTheSpeakerQueueArrives() =
        runTest {
            val phone = PlaybackState(item = QueueItem(id = "song", title = "Track", artist = null, album = null, coverArtId = null))
            val speaker = phone.copy(speakerName = "Desk")
            val playback = MutableStateFlow(phone)
            val position = MutableStateFlow(12_000L)
            val shown = mutableListOf<Pair<PlaybackState, Long>>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                nowPlayingPresentation(playback, position).collect { shown += it }
            }
            runCurrent()

            playback.value = PlaybackState(speakerName = "Desk")
            position.value = 0
            advanceTimeBy(CAST_UI_TRANSITION_MS - 1)
            assertEquals(listOf(phone to 12_000L), shown)

            playback.value = speaker
            position.value = 13_000L
            runCurrent()
            assertEquals(speaker to 13_000L, shown.last())

            val empty = PlaybackState(speakerName = "Desk")
            playback.value = empty
            position.value = 0
            advanceTimeBy(CAST_UI_TRANSITION_MS)
            runCurrent()
            assertEquals(empty to 0L, shown.last())
        }

    @Test
    fun onlyShowsConnectingIfTheReconnectPersists() =
        runTest {
            val connection = MutableStateFlow(CastConnectionState.Connected)
            val shown = mutableListOf<CastConnectionState>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                nowPlayingCastConnection(connection).collect { shown += it }
            }
            runCurrent()

            connection.value = CastConnectionState.Connecting
            advanceTimeBy(CAST_UI_TRANSITION_MS - 1)
            connection.value = CastConnectionState.Connected
            runCurrent()
            assertEquals(listOf(CastConnectionState.Connected), shown.distinct())

            connection.value = CastConnectionState.Connecting
            advanceTimeBy(CAST_UI_TRANSITION_MS)
            runCurrent()
            assertEquals(CastConnectionState.Connecting, shown.last())
        }
}
