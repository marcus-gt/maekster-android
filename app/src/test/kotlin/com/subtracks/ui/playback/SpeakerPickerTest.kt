package com.subtracks.ui.playback

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.captureRoboImage
import com.subtracks.data.musicassistant.GroupChange
import com.subtracks.data.musicassistant.MaCurrentMedia
import com.subtracks.data.musicassistant.MaPlaybackState
import com.subtracks.data.musicassistant.MaPlayer
import com.subtracks.playback.PlaybackTarget
import com.subtracks.ui.theme.MaeksterTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = RobolectricDeviceQualifiers.PixelXL)
class SpeakerPickerTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun offersBothWaysToMovePlaybackFromAGroup() {
        val moves = mutableListOf<Pair<PlaybackTarget.Speaker, Boolean>>()
        compose.setContent {
            MaeksterTheme {
                SpeakerPicker(
                    phoneOutput = null,
                    openSystemOutput = null,
                    players =
                        listOf(
                            MaPlayer("desk", "Desk", groupMembers = listOf("desk", "shelf")),
                            MaPlayer("shelf", "Shelf", syncedTo = "desk"),
                            MaPlayer("studio", "Studio", canGroupWith = listOf("shelf")),
                        ),
                    target = PlaybackTarget.Speaker("desk"),
                    onSelect = { error("Grouped transfer needs a choice") },
                    onDismiss = {},
                    hasCastQueue = true,
                    onGroupTransfer = { speaker, moveMembers -> moves += speaker to moveMembers },
                )
            }
        }

        compose.onNodeWithText("Studio").performClick()
        compose.onNodeWithText("Move playback to Studio").assertIsDisplayed()
        compose.onNodeWithText("Move with grouped speakers").performClick()
        compose.onNodeWithText("Move and separate speakers").performClick()
        compose.runOnIdle {
            val studio = PlaybackTarget.Speaker("studio")
            assertEquals(listOf(studio to true, studio to false), moves)
        }
    }

    @Test
    fun groupsFromTheSheetAndOffersRecoveryAfterConfirmationTimesOut() {
        val change = mutableStateOf<GroupChange?>(null)
        val actions = mutableListOf<String>()
        compose.setContent {
            MaeksterTheme {
                SpeakerPicker(
                    phoneOutput = null,
                    openSystemOutput = null,
                    players = listOf(MaPlayer("desk", "Desk", canGroupWith = listOf("shelf")), MaPlayer("shelf", "Shelf")),
                    target = PlaybackTarget.Speaker("desk"),
                    onSelect = {},
                    onDismiss = {},
                    groupChange = change.value,
                    onSetGrouped = { speaker, grouped ->
                        actions += "$speaker:$grouped"
                        change.value = GroupChange(speaker)
                    },
                    onRecoverGroup = { actions += it },
                )
            }
        }

        compose.onNodeWithText("Play together").assertIsDisplayed()
        compose
            .onAllNodes(
                androidx.compose.ui.test
                    .hasText("Shelf"),
            )[0]
            .performClick()
        compose
            .onAllNodes(
                androidx.compose.ui.test
                    .hasText("Shelf"),
            )[0]
            .assertIsNotEnabled()
        compose.onNodeWithText("Updating Shelf").assertIsDisplayed()
        compose.runOnIdle { change.value = GroupChange("shelf", recovery = true) }
        compose.onNodeWithText("Ungroup Shelf").performClick()
        compose.runOnIdle { assertEquals(listOf("shelf:true", "shelf"), actions) }
    }

    @Test
    fun showsPhoneOutputAndSpeakerStatusAndSelectsOnlyAvailableSpeakers() {
        var selected: PlaybackTarget = PlaybackTarget.Phone
        var opens = 0
        compose.setContent {
            MaeksterTheme {
                SpeakerPicker(
                    phoneOutput = "USB headset",
                    openSystemOutput = { opens++ },
                    players =
                        listOf(
                            MaPlayer(
                                "desk",
                                "Desk",
                                playbackState = MaPlaybackState.Playing,
                                currentMedia = MaCurrentMedia(null, "Test track", null, null, null, null, null),
                            ),
                            MaPlayer("shelf", "Shelf", playbackState = MaPlaybackState.Paused),
                            MaPlayer("reading", "Reading nook", playbackState = MaPlaybackState.Idle),
                            MaPlayer("studio", "Studio", activeSource = "Aux"),
                            MaPlayer("patio", "Patio", available = false),
                        ),
                    target = PlaybackTarget.Phone,
                    onSelect = { selected = it },
                    onDismiss = {},
                )
            }
        }

        compose.onNodeWithText("This phone").assertIsDisplayed()
        compose.onNodeWithText("USB headset").assertIsDisplayed()
        compose.onNodeWithText("Playing · Test track").assertIsDisplayed()
        compose.onNodeWithText("Paused").assertIsDisplayed()
        compose.onNodeWithText("Idle").assertIsDisplayed()
        compose.onNodeWithText("Aux in use").assertIsDisplayed()
        compose.onNodeWithText("Unavailable").assertIsDisplayed()
        compose.onNodeWithText("Patio").assertIsNotEnabled()
        compose.onNodeWithText("Change audio output").performClick()
        compose.onNodeWithText("Desk").performClick()
        compose.runOnIdle {
            assertEquals(1, opens)
            assertEquals(PlaybackTarget.Speaker("desk"), selected)
        }
        compose.onAllNodes(isRoot()).fetchSemanticsNodes().indices.last().let { index ->
            compose.onAllNodes(isRoot())[index].captureRoboImage("src/test/screenshots/cast_speaker_picker.png")
        }
    }
}
