package com.subtracks.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import com.subtracks.data.musicassistant.MaConnectionState
import com.subtracks.data.musicassistant.MaServerInfo
import com.subtracks.data.musicassistant.MaUser
import com.subtracks.data.musicassistant.MusicAssistantSettingsState
import com.subtracks.data.musicassistant.MusicAssistantTestResult
import com.subtracks.ui.theme.MaeksterTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MusicAssistantSettingsDialogTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun offHidesTheConnectionForm() {
        var enabled = false
        show(MusicAssistantSettingsState(), onEnabledChange = { enabled = it })
        composeRule.onNodeWithTag("musicAssistantEnabled").assertIsOff().performClick()
        composeRule.onNodeWithTag("musicAssistantToken").assertDoesNotExist()
        composeRule.onNodeWithText("Test connection").assertDoesNotExist()
        assertTrue(enabled)
    }

    @Test
    fun formTestsTheEnteredCredentialsForTheActiveSource() {
        var submitted: Triple<Long, String, String>? = null
        show(MusicAssistantSettingsState(enabled = true), onTest = { source, url, token -> submitted = Triple(source, url, token) })
        composeRule.onNodeWithText("Test connection").assertIsNotEnabled()
        composeRule.onNodeWithTag("musicAssistantUrl").performTextInput("https://music-assistant.example")
        composeRule.onNodeWithTag("musicAssistantToken").performTextInput("test-token")
        composeRule.onNodeWithText("Test connection").performScrollTo().performClick()
        assertEquals(Triple(1L, "https://music-assistant.example", "test-token"), submitted)
    }

    @Test
    fun anotherSourcesTokenCannotBeReused() {
        show(MusicAssistantSettingsState(enabled = true, url = "https://music-assistant.example", sourceId = 2))
        composeRule.onNodeWithText("Casting is configured for another music server.").assertExists()
        composeRule.onNodeWithText("Test connection").assertIsNotEnabled()
    }

    @Test
    fun unreadableTokenExplainsHowToReconnectAndCanBeRemoved() {
        var disconnected = false
        show(
            MusicAssistantSettingsState(enabled = true, url = "https://music-assistant.example", sourceId = 1, needsToken = true),
            onDisconnect = { disconnected = true },
        )
        composeRule.onNodeWithText("Casting needs a new token").assertExists()
        composeRule.onNodeWithTag("musicAssistantToken").assertExists()
        composeRule.onNodeWithText("Test connection").assertIsNotEnabled()
        composeRule.onNodeWithText("Disconnect").performScrollTo().performClick()
        assertTrue(disconnected)
    }

    @Test
    fun rejectedTokenAlsoExplainsHowToReconnect() {
        show(
            MusicAssistantSettingsState(enabled = true),
            form = MusicAssistantForm(result = MusicAssistantTestResult.Failure.NeedsToken),
        )
        composeRule.onNodeWithText("Casting needs a new token").assertExists()
    }

    @Test
    fun successfulConnectionShowsServerUserAndSchemaNote() {
        val connection =
            MaConnectionState.Connected(
                MaServerInfo(null, "2.10.16", 66, null, "Example MA"),
                MaUser(null, "listener", "user"),
            )
        show(
            MusicAssistantSettingsState(enabled = true, url = "https://music-assistant.example", sourceId = 1),
            form = MusicAssistantForm(result = MusicAssistantTestResult.Success(connection)),
        )
        composeRule.onNodeWithText("Connected to Example MA · 2.10.16").assertExists()
        composeRule.onNodeWithText("listener · role: user").assertExists()
        composeRule.onNodeWithText("Server schema 66 differs from the expected schema 65.").assertExists()
        composeRule.onRoot().captureRoboImage("src/test/screenshots/settings_music_assistant.png")
    }

    private fun show(
        state: MusicAssistantSettingsState,
        form: MusicAssistantForm = MusicAssistantForm(),
        onEnabledChange: (Boolean) -> Unit = {},
        onTest: (Long, String, String) -> Unit = { _, _, _ -> },
        onDisconnect: () -> Unit = {},
    ) {
        composeRule.setContent {
            MaeksterTheme {
                MusicAssistantSettingsDialog(state, form, 1, onEnabledChange, onTest, onDisconnect, onDismiss = {})
            }
        }
    }
}
