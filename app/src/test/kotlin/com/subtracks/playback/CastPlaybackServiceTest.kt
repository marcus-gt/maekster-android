package com.subtracks.playback

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.model.Album
import com.subtracks.data.model.QueueEntry
import com.subtracks.data.model.QueueKind
import com.subtracks.data.model.Song
import com.subtracks.data.model.Source
import com.subtracks.data.model.SubsonicSource
import com.subtracks.data.musicassistant.CastConnectionState
import com.subtracks.data.musicassistant.CastQueueMapper
import com.subtracks.data.musicassistant.CastSession
import com.subtracks.data.musicassistant.FakeMusicAssistantApi
import com.subtracks.data.musicassistant.MaPlaybackState
import com.subtracks.data.musicassistant.MaQueueOption
import com.subtracks.data.net.ServerHeaders
import com.subtracks.data.prefs.MusicAssistantSettings
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.repo.QueueRepository
import com.subtracks.di.appModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class CastPlaybackServiceTest {
    @Test
    fun aBrowserSelectionConnectsThePhoneAndAppliesTheAlbumWindowExactlyOnce() {
        setOnline()
        withService { service, session, _, _, playback, _ ->
            val db = GlobalContext.get().get<SubtracksDatabase>()
            runBlocking {
                db.sourcesDao().upsertSubsonicSource(SubsonicSource(1, "test", "", useTokenAuth = false))
                db.libraryDao().upsertAlbums(listOf(Album(1, "a/b", null, "Record", "Artist", 1, "cv/1", null, null, null, 2)))
                db.libraryDao().upsertSongs(
                    listOf(
                        Song(1, "first", "a/b", null, "First", "Record", "Artist", 200, 1, 1, null),
                        Song(1, "second", "a/b", null, "Second", "Record", "Artist", 200, 2, 1, null),
                    ),
                )
            }
            allowControllerBinding(service)
            val connecting = MediaBrowser.Builder(service, session.token).buildAsync()
            await { connecting.isDone }
            val browser = connecting.get()
            try {
                val albums = browser.getChildren("home", 0, 10, null)
                await { albums.isDone }
                val album = requireNotNull(albums.get().value).first { it.mediaId == "album/1/a%2Fb" }
                assertEquals("Record", album.mediaMetadata.title)
                val cover = AutoArtUris.cover(service, 1, "cv/1")
                assertEquals(cover, album.mediaMetadata.artworkUri)
                val subscription = browser.subscribe(album.mediaId, null)
                await { subscription.isDone }
                assertEquals(0, subscription.get().resultCode)
                val rows = browser.getChildren(album.mediaId, 0, 10, null)
                await { rows.isDone }
                val tracks = requireNotNull(rows.get().value)
                assertEquals(listOf("Play", "Shuffle", "First", "Second"), tracks.map { it.mediaMetadata.title })
                assertEquals(listOf(null, null, cover, cover), tracks.map { it.mediaMetadata.artworkUri })
                assertFalse(playback.ready.value)
                var transitions = 0
                session.player.addListener(
                    object : Player.Listener {
                        override fun onMediaItemTransition(
                            mediaItem: MediaItem?,
                            reason: Int,
                        ) {
                            transitions++
                        }
                    },
                )
                browser.setMediaItem(tracks.last())
                await {
                    playback.ready.value && playback.state.value.item
                        ?.id == "second"
                }
                assertEquals(1, transitions)
                assertEquals(2, session.player.mediaItemCount)
                assertEquals(1, session.player.currentMediaItemIndex)
                assertEquals("second", session.player.currentMediaItem?.mediaId)
                assertFalse(session.player.playWhenReady)
                assertEquals(1L, runBlocking { db.queueDao().cursor()?.queuePosition })
                assertEquals(
                    "a/b",
                    runBlocking {
                        db
                            .queueDao()
                            .entries()
                            .single()
                            .refId
                    },
                )
            } finally {
                browser.release()
            }
        }
    }

    @Test
    fun aColdBrowserGetsHomeAndLibraryTabsAndTheSavedQueuePausedSoTheCarCanResumeIt() =
        withService { service, session, _, _, playback, _ ->
            assertEquals(true, session is MediaLibrarySession)
            setOnline()
            allowControllerBinding(service)
            val queues = GlobalContext.get().get<QueueRepository>()
            runBlocking {
                GlobalContext
                    .get()
                    .get<SubtracksDatabase>()
                    .sourcesDao()
                    .upsertSubsonicSource(SubsonicSource(1, "test", "", useTokenAuth = false))
                queues.replace(listOf(QueueEntry(position = 0, sourceId = 1, kind = QueueKind.Song, refId = "present")))
                queues.setCursor(0)
            }
            val connecting = MediaBrowser.Builder(service, session.token).buildAsync()
            await { connecting.isDone }
            val browser = connecting.get()
            try {
                val root = browser.getLibraryRoot(null)
                await { root.isDone }
                val tabs = browser.getChildren(requireNotNull(root.get().value).mediaId, 0, 10, null)
                await { tabs.isDone }
                val items = requireNotNull(tabs.get().value)
                assertEquals(listOf("home", "library"), items.map { it.mediaId })
                assertEquals(listOf(true, true), items.map { it.mediaMetadata.isBrowsable })
                await { playback.ready.value && session.player.currentMediaItem?.mediaId == "present" }
                assertFalse(session.player.playWhenReady)
                assertEquals(1, session.player.mediaItemCount)
            } finally {
                browser.release()
            }
        }

    @Test
    fun theSameSessionSwitchesPlayersAndShowsFavouritesOnlyForMirroredCastItems() =
        withService { _, session, api, cast, playback, preferences ->
            val db =
                org.koin.core.context.GlobalContext
                    .get()
                    .get<SubtracksDatabase>()
            val local = session.player
            local.setMediaItem(
                MediaItem
                    .Builder()
                    .setMediaId("phone-track")
                    .setUri("file:///dev/null")
                    .build(),
            )
            local.playWhenReady = true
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
        }

    @Test
    fun instantMixJoinsTheSessionWideButtonsOnlyWhileACarIsConnected() =
        withService { service, session, _, _, _, _ ->
            // Every controller here shares the app's package, so a hint marks the browser that plays the car.
            PlaybackService.carControllerForTest = { it.connectionHints.getBoolean("car") }
            try {
                session.player.setMediaItem(
                    MediaItem
                        .Builder()
                        .setMediaId("present")
                        .setUri("file:///dev/null")
                        .build(),
                )
                await { session.mediaButtonPreferences.map { it.icon } == listOf(CommandButton.ICON_HEART_UNFILLED) }
                allowControllerBinding(service)
                val connecting =
                    MediaBrowser
                        .Builder(service, session.token)
                        .setConnectionHints(Bundle().apply { putBoolean("car", true) })
                        .buildAsync()
                await { connecting.isDone }
                val car = connecting.get()
                // Android Auto reads the platform session, which follows the session-wide list, not the car's own.
                await {
                    session.mediaButtonPreferences.map { it.icon } ==
                        listOf(CommandButton.ICON_HEART_UNFILLED, CommandButton.ICON_RADIO)
                }
                assertEquals(MIX_COMMAND, session.mediaButtonPreferences.last().sessionCommand)
                car.release()
                await { session.mediaButtonPreferences.map { it.icon } == listOf(CommandButton.ICON_HEART_UNFILLED) }
            } finally {
                PlaybackService.carControllerForTest = null
            }
        }

    @Test
    fun publishesCastMediaControlsFromItsRegisteredSession() =
        withService { service, session, api, cast, playback, _ ->
            assertEquals(listOf(session), service.sessions)
            await { playback.castEnabled.value }
            playback.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
            await { cast.queue.value != null }
            runBlocking { api.playMedia("speaker", listOf("opensubsonic://track/present"), MaQueueOption.Replace) }

            val manager = service.getSystemService(NotificationManager::class.java)
            await {
                manager.activeNotifications.any {
                    it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == "present" &&
                        it.notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
                }
            }
        }

    @Test
    fun swipeAwayPausesTheSpeakerByDefault() = verifyCastSwipeAway(stopMusic = null)

    @Test
    fun swipeAwayCanDisconnectWithoutPausingTheSpeaker() = verifyCastSwipeAway(stopMusic = false)

    private fun verifyCastSwipeAway(stopMusic: Boolean?) =
        withService { service, session, api, cast, playback, preferences ->
            if (stopMusic != null) runBlocking { preferences.setStopMusicOnSwipeAway(stopMusic) }
            await { playback.castEnabled.value }
            playback.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
            await { session.player is MusicAssistantPlayer && cast.queue.value != null }
            runBlocking {
                api.playMedia("speaker", listOf("opensubsonic://track/present"), MaQueueOption.Replace)
                api.seek("speaker", 12)
            }
            await { session.player.playWhenReady }

            service.onTaskRemoved(null)
            await { ReflectionHelpers.getField<MediaSession?>(service, "session") == null }
            assertEquals(stopMusic != false, "player_queues/pause speaker" in api.commands)
            await { cast.connection.value == CastConnectionState.Off }
            assertEquals("speaker", runBlocking { preferences.musicAssistantSpeaker().first() })

            cast.setForeground(true)
            await { cast.queue.value?.items == 1 }
            assertEquals(12.0, cast.queue.value?.elapsedTime)
            assertEquals(if (stopMusic == false) MaPlaybackState.Playing else MaPlaybackState.Paused, cast.queue.value?.state)
        }

    @Test
    fun swipeAwayStopsTheServiceWhenPhonePlaybackIsPausedEvenWithTheSettingOff() =
        withService { service, _, _, _, _, preferences ->
            runBlocking { preferences.setStopMusicOnSwipeAway(false) }
            service.onTaskRemoved(null)
            await { ReflectionHelpers.getField<MediaSession?>(service, "session") == null }
        }

    @Test
    fun swipeAwayPausesActivePhonePlaybackByDefault() = verifyActivePhoneSwipeAway(stopMusic = true)

    @Test
    fun swipeAwayCanKeepActivePhonePlaybackAndItsSession() = verifyActivePhoneSwipeAway(stopMusic = false)

    private fun verifyActivePhoneSwipeAway(stopMusic: Boolean) =
        withService { service, session, _, _, _, preferences ->
            if (!stopMusic) runBlocking { preferences.setStopMusicOnSwipeAway(false) }
            val phone = session.player as ForwardingPlayer
            val exoPlayer = phone.wrappedPlayer as ExoPlayer
            exoPlayer.setMediaSource(SilenceMediaSource.Factory().setDurationUs(60_000_000).createMediaSource())
            phone.prepare()
            phone.play()
            check(phone.playWhenReady && phone.playbackState != Player.STATE_IDLE)
            var paused = false
            phone.addListener(
                object : Player.Listener {
                    override fun onPlayWhenReadyChanged(
                        playWhenReady: Boolean,
                        reason: Int,
                    ) {
                        if (!playWhenReady) paused = true
                    }
                },
            )

            service.onTaskRemoved(null)
            await { ReflectionHelpers.getField<Job?>(service, "taskRemovalJob")?.isCompleted == true }
            assertEquals(stopMusic, paused)
            assertEquals(
                if (stopMusic) null else session,
                ReflectionHelpers.getField<MediaSession?>(service, "session"),
            )
        }

    private fun withService(
        block: (PlaybackService, MediaSession, FakeMusicAssistantApi, CastSession, PlaybackController, UserPreferences) -> Unit,
    ) {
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
                modules(
                    appModule(context, OkHttpClient(), ServerHeaders()),
                    module {
                        single { cast }
                        single { fakeUserPreferences() }
                    },
                )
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
                val instance = service.get()
                val session = ReflectionHelpers.getField<MediaSession>(instance, "session")
                block(instance, session, api, cast, koin.get(), preferences)
            } finally {
                service.destroy()
            }
        } finally {
            scope.cancel()
            stopKoin()
        }
    }

    private fun setOnline() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val network = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(network).setNetworkCapabilities(requireNotNull(network.activeNetwork), capabilities)
    }

    private fun allowControllerBinding(service: PlaybackService) {
        val binder = service.onBind(Intent(MediaLibraryService.SERVICE_INTERFACE))
        shadowOf(service.application)
            .setComponentNameAndServiceForBindService(ComponentName(service, PlaybackService::class.java), binder)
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
