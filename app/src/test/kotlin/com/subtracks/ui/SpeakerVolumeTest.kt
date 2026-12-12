package com.subtracks.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.data.musicassistant.CastConnectionState
import com.subtracks.data.musicassistant.CastSpeakerControls
import com.subtracks.data.musicassistant.FakeMusicAssistantApi
import com.subtracks.data.musicassistant.MaPlayer
import com.subtracks.playback.PlaybackState
import com.subtracks.playback.PlaybackTarget
import com.subtracks.ui.playback.NowPlayingScreen
import com.subtracks.ui.playback.SpeakerVolume
import com.subtracks.ui.playback.speakerGroup
import com.subtracks.ui.theme.MaeksterTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpeakerVolumeTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun speakerSliderUsesReportedLevelAndUnsupportedSpeakerOnlyShowsMute() =
        runTest {
            val adjustable = MaPlayer("a", "Speaker A", volumeLevel = 17, volumeControl = "native")
            val muteOnly =
                MaPlayer("b", "Speaker B", volumeLevel = 23, volumeControl = "none", muteControl = "native", volumeMuted = true)
            val controls = controls(backgroundScope, listOf(adjustable, muteOnly))
            composeRule.setContent {
                MaeksterTheme {
                    Column {
                        SpeakerVolume(adjustable, controls)
                        SpeakerVolume(muteOnly, controls)
                    }
                }
            }

            composeRule.onNodeWithContentDescription("Speaker A volume").assert(progress(17f))
            composeRule.onNodeWithContentDescription("Speaker B volume").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Mute Speaker B").assertExists()
        }

    @Test
    fun nowPlayingShowsGroupVolumeWhenTheTargetFollowsALeader() =
        runTest {
            val leader = MaPlayer("a", volumeLevel = 18, groupVolume = 25, volumeControl = "native", groupMembers = listOf("a", "b"))
            val member = MaPlayer("b", volumeLevel = 25, volumeControl = "native", syncedTo = "a")
            val players = listOf(leader, member)
            val controls = controls(backgroundScope, players)
            composeRule.setContent {
                MaeksterTheme {
                    NowPlayingScreen(
                        state = PlaybackState(),
                        positionMs = 0,
                        title = "",
                        coverArt = null,
                        artwork = null,
                        onBack = {},
                        onQueue = {},
                        onPlayPause = {},
                        onNext = {},
                        onPrevious = {},
                        onSeek = {},
                        speakerVolume = {
                            speakerGroup(players, PlaybackTarget.Speaker("b"))?.let {
                                SpeakerVolume(it, controls, group = true)
                            }
                        },
                    )
                }
            }

            composeRule.onNodeWithContentDescription("Group volume").assert(progress(25f))
        }

    private fun controls(
        scope: kotlinx.coroutines.CoroutineScope,
        players: List<MaPlayer>,
    ) = CastSpeakerControls(
        FakeMusicAssistantApi(players),
        MutableStateFlow(players.associateBy(MaPlayer::playerId)),
        MutableStateFlow(CastConnectionState.Off),
        scope,
        { 0L },
    )

    private fun progress(value: Float) =
        SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(value, 0f..100f))
}
