package com.subtracks.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.captureRoboImage
import com.subtracks.data.model.MusicFolder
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
class LibrariesSettingsScreenshotTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun showsNamedSwitchesAndWhyTheLastEnabledLibraryIsLocked() {
        val music = MusicFolder(1, "music", "Music", 0)
        val archive = MusicFolder(1, "archive", "Archive", 1, enabled = false)
        val changes = mutableListOf<Pair<MusicFolder, Boolean>>()
        composeRule.setContent {
            MaeksterTheme {
                LibrariesSettingsScreen(listOf(music, archive), { folder, enabled -> changes.add(folder to enabled) }, {})
            }
        }

        composeRule.onNodeWithText("Music").assertIsOn().assertIsNotEnabled()
        composeRule.onNodeWithText("Keep at least one library visible.").assertExists()
        composeRule.onNodeWithText("Hidden libraries stay synced, and their downloads stay on this device.").assertExists()
        composeRule
            .onNodeWithText("Archive")
            .assertIsOff()
            .assertIsEnabled()
            .performClick()
        assertEquals(listOf(archive to true), changes)
        composeRule.onRoot().captureRoboImage("src/test/screenshots/settings_libraries.png")
    }
}
