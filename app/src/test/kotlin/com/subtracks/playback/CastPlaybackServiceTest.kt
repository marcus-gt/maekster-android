package com.subtracks.playback

import android.content.Context
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.model.Song
import com.subtracks.data.model.Source
import com.subtracks.data.musicassistant.CastQueueMapper
import com.subtracks.data.musicassistant.CastSession
import com.subtracks.data.musicassistant.FakeMusicAssistantApi
import com.subtracks.data.musicassistant.MaQueueOption
import com.subtracks.data.net.ServerHeaders
import com.subtracks.data.prefs.MusicAssistantSettings
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.di.appModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class CastPlaybackServiceTest {
    @Test
    fun theSameSessionSwitchesPlayersAndShowsFavouritesOnlyForMirroredCastItems() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val api = FakeMusicAssistantApi(listOf(FakeMusicAssistantApi.speaker("speaker", "Speaker", 5)))
        val settings =
            MusicAssistantSettings(
                enabled = true,
                url = "https://ma.example.test",
                sourceId = 1,
                tokenCiphertext = FakeMusicAssistantApi.TOKEN,
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val cast =
            CastSession(
                api,
                MutableStateFlow(settings),
                MutableStateFlow(1L),
                MutableStateFlow(false),
                MutableStateFlow(true),
                { it },
                scope,
                CastQueueMapper({ _, _ -> emptyList() }, { _, _ -> null }),
            )
        val koin =
            startKoin {
                modules(appModule(context, OkHttpClient(), ServerHeaders()), module { single { cast } })
            }.koin
        try {
            val db = koin.get<SubtracksDatabase>()
            val preferences = koin.get<UserPreferences>()
            runBlocking {
                db.sourcesDao().insertSource(Source(1, "Test library", "https://music.example.test", true, 0))
                db.libraryDao().upsertSongs(listOf(Song(1, "present", null, null, "Present", null, null, 200, null, null, 1)))
                preferences.setMusicAssistantEnabled(true)
                preferences.setMusicAssistantAccount(settings.url, 1, null, FakeMusicAssistantApi.TOKEN)
            }
            val service = Robolectric.buildService(PlaybackService::class.java).create()
            try {
                val session = ReflectionHelpers.getField<MediaSession>(service.get(), "session")
                val local = session.player
                local.setMediaItem(
                    MediaItem
                        .Builder()
                        .setMediaId("phone-track")
                        .setUri("file:///dev/null")
                        .build(),
                )
                local.playWhenReady = true
                val playback = koin.get<PlaybackController>()
                await { playback.castEnabled.value }
                playback.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
                await { session.player !== local && cast.queue.value != null }
                assertFalse(local.playWhenReady)
                assertSame(local, PlaybackService.phonePlayer)
                assertEquals("phone-track", local.currentMediaItem?.mediaId)

                runBlocking {
                    api.playMedia(
                        "speaker",
                        listOf("opensubsonic://track/present", "opensubsonic://track/missing"),
                        MaQueueOption.Replace,
                    )
                }
                await { session.mediaButtonPreferences.singleOrNull()?.icon == CommandButton.ICON_HEART_FILLED }
                runBlocking { api.next("speaker") }
                await { session.player.mediaMetadata.title == "missing" && session.mediaButtonPreferences.isEmpty() }
                runBlocking {
                    db.libraryDao().upsertSongs(listOf(Song(1, "missing", null, null, "Newly synced", null, null, 200, null, null, null)))
                }
                await { session.mediaButtonPreferences.singleOrNull()?.icon == CommandButton.ICON_HEART_UNFILLED }
                runBlocking { db.libraryDao().deleteSongs(1, listOf("missing")) }
                await { session.mediaButtonPreferences.isEmpty() }

                runBlocking { preferences.setMusicAssistantEnabled(false) }
                await { session.player === local }
            } finally {
                service.destroy()
            }
        } finally {
            scope.cancel()
            stopKoin()
        }
    }

    private fun await(condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition() && System.nanoTime() < deadline) {
            main.idle()
            Thread.sleep(5)
        }
        check(condition()) { "Playback service did not reach the expected state" }
    }
}
