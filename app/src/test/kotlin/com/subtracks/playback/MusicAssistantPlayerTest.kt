package com.subtracks.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.DeviceInfo
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.data.musicassistant.CastQueueMapper
import com.subtracks.data.musicassistant.CastSession
import com.subtracks.data.musicassistant.FakeMusicAssistantApi
import com.subtracks.data.musicassistant.MaQueueOption
import com.subtracks.data.musicassistant.MaRepeatMode
import com.subtracks.data.prefs.MusicAssistantSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class MusicAssistantPlayerTest {
    @Test
    fun reportsQueueNeighboursArtworkAndPositionUntilTheSpeakerChangesInput() =
        runTest {
            val fixture = Fixture(this)
            fixture.playQueue()
            fixture.api.next(LEADER)
            fixture.api.seek(LEADER, 17)
            runCurrent()
            advanceTimeBy(500)

            val player = fixture.player
            assertEquals(3, player.mediaItemCount)
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals("second", player.mediaMetadata.title)
            assertEquals("first", player.getMediaItemAt(0).mediaMetadata.title)
            assertEquals("third", player.getMediaItemAt(2).mediaMetadata.title)
            assertEquals(CoverArtArtwork.uri("mf-second", 1), player.mediaMetadata.artworkUri)
            assertEquals(200_000, player.duration)
            assertEquals(17_500, player.currentPosition)
            assertTrue(player.isPlaying)

            fixture.api.updatePlayer(MEMBER) { it.copy(activeSource = LEADER) }
            runCurrent()
            assertTrue(player.isPlaying)
            assertTrue(
                player.mediaMetadata.artist
                    .toString()
                    .endsWith("Music Assistant"),
            )

            fixture.api.updatePlayer(MEMBER) { it.copy(activeSource = "line-in") }
            runCurrent()
            assertEquals(0, player.mediaItemCount)
            assertFalse(player.isPlaying)
            assertFalse(player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
            player.release()
        }

    @Test
    fun transportAndHardwareVolumeUseTheLeaderAndTrackChangesFromEvents() =
        runTest {
            val fixture = Fixture(this)
            fixture.playQueue()
            val player = fixture.player
            assertEquals(DeviceInfo.PLAYBACK_TYPE_REMOTE, player.deviceInfo.playbackType)
            assertEquals(0, player.deviceInfo.minVolume)
            assertEquals(100, player.deviceInfo.maxVolume)
            assertEquals(10, player.deviceVolume)

            player.pause()
            runCurrent()
            assertFalse(player.isPlaying)
            player.play()
            runCurrent()
            assertTrue(player.isPlaying)
            player.seekToNext()
            runCurrent()
            assertEquals("second", player.mediaMetadata.title)
            player.seekTo(14_900)
            runCurrent()
            assertEquals(14_000, player.currentPosition)
            player.seekToPrevious()
            runCurrent()
            assertEquals("first", player.mediaMetadata.title)
            player.increaseDeviceVolume(0)
            runCurrent()
            assertEquals(12, player.deviceVolume)
            player.decreaseDeviceVolume(0)
            runCurrent()
            assertEquals(10, player.deviceVolume)
            player.setDeviceVolume(7, 0)
            runCurrent()
            assertEquals(7, player.deviceVolume)
            assertEquals(
                listOf(
                    "player_queues/pause leader",
                    "player_queues/resume leader",
                    "player_queues/next leader",
                    "player_queues/seek leader 14",
                    "player_queues/previous leader",
                    "players/cmd/group_volume leader 12",
                    "players/cmd/group_volume leader 10",
                    "players/cmd/group_volume leader 7",
                ),
                fixture.api.commands.filter { it.inTransportOrVolumeCommands() },
            )
            player.release()
        }

    @Test
    fun nextWrapsFromTheLastItemWhenTheSpeakerRepeatsTheQueue() =
        runTest {
            val fixture = Fixture(this)
            fixture.playQueue()
            fixture.api.setRepeat(LEADER, MaRepeatMode.All)
            fixture.api.next(LEADER)
            fixture.api.next(LEADER)
            runCurrent()

            val player = fixture.player
            assertEquals("third", player.mediaMetadata.title)
            assertEquals("first", player.getMediaItemAt(player.nextMediaItemIndex).mediaMetadata.title)
            player.seekToNext()
            runCurrent()
            assertEquals("first", player.mediaMetadata.title)
            player.release()
        }

    private fun String.inTransportOrVolumeCommands(): Boolean =
        substringBefore(' ') in
            setOf(
                "player_queues/pause",
                "player_queues/resume",
                "player_queues/next",
                "player_queues/seek",
                "player_queues/previous",
                "players/cmd/group_volume",
            )

    private class Fixture(
        private val scope: TestScope,
    ) {
        val api =
            FakeMusicAssistantApi(
                listOf(
                    FakeMusicAssistantApi.speaker(LEADER, "Speaker A", 10).copy(groupMembers = listOf(LEADER, MEMBER)),
                    FakeMusicAssistantApi.speaker(MEMBER, "Speaker B", 5).copy(syncedTo = LEADER),
                ),
            )
        private val target = MutableStateFlow<PlaybackTarget>(PlaybackTarget.Speaker(MEMBER))
        private val session =
            CastSession(
                api,
                MutableStateFlow(
                    MusicAssistantSettings(
                        enabled = true,
                        url = "https://ma.example.test",
                        tokenCiphertext = FakeMusicAssistantApi.TOKEN,
                        sourceId = 1,
                    ),
                ),
                MutableStateFlow(1L),
                MutableStateFlow(false),
                MutableStateFlow(true),
                { it },
                scope.backgroundScope,
                CastQueueMapper({ _, _ -> emptyList() }, { _, _ -> null }),
                wallTimeMs = { (api.serverNowSeconds * 1_000).toLong() + scope.testScheduler.currentTime },
                nowMs = { scope.testScheduler.currentTime },
            )
        val player = MusicAssistantPlayer(Looper.getMainLooper(), scope.backgroundScope, session, target, "Music Assistant")

        suspend fun playQueue() {
            session.setSpeakerTarget(MEMBER)
            scope.runCurrent()
            api.playMedia(LEADER, listOf("first", "second", "third").map { "opensubsonic://track/$it" }, MaQueueOption.Replace)
            scope.runCurrent()
        }
    }

    private companion object {
        const val LEADER = "leader"
        const val MEMBER = "member"
    }
}
