package com.subtracks.ui.playback

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.TEST_TIMEOUT_MS
import com.subtracks.awaitUntil
import com.subtracks.cancelAndJoinBlocking
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createTestDatabase
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.download.FakeDownloadEngine
import com.subtracks.data.lyrics.LyricsLoader
import com.subtracks.data.model.Song
import com.subtracks.data.model.Source
import com.subtracks.data.musicassistant.CastConnectionState
import com.subtracks.data.musicassistant.CastQueueMapper
import com.subtracks.data.musicassistant.CastSession
import com.subtracks.data.musicassistant.FakeMusicAssistantApi
import com.subtracks.data.musicassistant.MaCurrentMedia
import com.subtracks.data.musicassistant.MaPlaybackState
import com.subtracks.data.musicassistant.MaPlayer
import com.subtracks.data.musicassistant.MusicAssistantApi
import com.subtracks.data.musicassistant.MusicAssistantException
import com.subtracks.data.prefs.LyricsPreferences
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.LibraryRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.security.FakeCredentialStore
import com.subtracks.data.source.ServerActionSink
import com.subtracks.data.source.StarType
import com.subtracks.playback.FakePlayerConnection
import com.subtracks.playback.FakePlayerHandle
import com.subtracks.playback.PlaybackController
import com.subtracks.playback.PlaybackTarget
import com.subtracks.playback.RepeatMode
import com.subtracks.ui.library.TrackRow
import com.subtracks.ui.theme.MaeksterTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NowPlayingRouteTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)

    private lateinit var db: SubtracksDatabase
    private lateinit var handle: FakePlayerHandle
    private lateinit var controller: PlaybackController
    private lateinit var library: LibraryRepository
    private lateinit var downloads: DownloadRepository

    private lateinit var sources: SourceRepository
    private val network = MutableStateFlow(true)

    private val prefs = fakeUserPreferences()

    private val serverActions =
        object : ServerActionSink {
            override suspend fun nowPlaying(songId: String) = Unit

            override suspend fun scrobble(
                songId: String,
                time: Long,
            ) = Unit

            override suspend fun setStar(
                type: StarType,
                id: String,
                starred: Boolean,
            ) = Unit
        }

    private fun setUpState(fake: MusicAssistantApi? = null) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val artworkStore = ArtworkStore(File(context.cacheDir, "art"))
        db = createTestDatabase()
        sources = SourceRepository(db, OkHttpClient(), prefs, artworkStore, FakeCredentialStore(), scope = repoScope)
        val queues = QueueRepository(db)
        downloads =
            DownloadRepository(
                db,
                sources,
                FakeDownloadEngine(),
                File(context.cacheDir, "downloads-${System.nanoTime()}"),
                artworkStore = artworkStore,
                artworkFetcher = { ByteArray(0) },
                scope = repoScope,
            ).also { it.start() }
        library = LibraryRepository(db, sources, serverActions, prefs, scope = repoScope)
        handle = FakePlayerHandle()
        val castSession =
            fake?.let {
                CastSession(
                    api = it,
                    settings = prefs.musicAssistant(),
                    activeSourceId = sources.activeSourceId(),
                    offline = sources.offline,
                    networkAvailable = network,
                    decryptToken = { token -> token },
                    scope = controllerScope,
                    mapper = CastQueueMapper(db.queueDao()::visibleSongs, { _, _ -> null }),
                ).also { session -> session.setForeground(true) }
            }
        controller =
            PlaybackController(
                sources,
                queues,
                FakePlayerConnection(handle),
                downloads,
                showMessage = {},
                scope = controllerScope,
                networkAvailable = network,
                castSession = castSession,
                castPreferences = prefs.takeIf { castSession != null },
            )
    }

    private fun seedAlbum(count: Int) {
        runBlocking {
            db.sourcesDao().upsertSource(Source(1, "source 1", "http://localhost:1", true, 1))
            db.libraryDao().upsertSongs(
                (1..count).map { track ->
                    Song(
                        sourceId = 1,
                        id = "s$track",
                        albumId = "al1",
                        artistId = "ar1",
                        title = "Song $track",
                        album = "Album",
                        artist = "Artist",
                        duration = 100,
                        track = track.toLong(),
                        disc = 1,
                        starred = null,
                        genre = null,
                    )
                },
            )
        }
    }

    @After
    fun tearDown() {
        cancelAndJoinBlocking(controllerScope, repoScope)
        db.close()
        dispatcher.close()
    }

    @Test
    fun castFailuresAreVisibleInBothViewsAndLeaveThePhonePaused() {
        val fake = FakeMusicAssistantApi(listOf(MaPlayer("desk", "Desk")))
        val serverAvailable = MutableStateFlow(true)
        val api =
            object : MusicAssistantApi by fake {
                override suspend fun connect(
                    url: String,
                    token: String,
                ) = if (serverAvailable.value) fake.connect(url, token) else throw MusicAssistantException.Disconnected()
            }
        setUpState(api)
        seedAlbum(1)
        runBlocking {
            prefs.setMusicAssistantEnabled(true)
            prefs.setMusicAssistantAccount("wss://example.test/ws", 1, null, FakeMusicAssistantApi.TOKEN)
        }
        val session = checkNotNull(controller.castSession)
        awaitUntil("waiting for speakers") { session.players.value.isNotEmpty() && controller.castEnabled.value }
        controller.playAlbum(1, "al1", 0)
        awaitUntil("waiting for phone playback") { handle.playWhenReady }
        controller.selectPlaybackTarget(PlaybackTarget.Speaker("desk"))
        awaitUntil("waiting for casting") {
            controller.target.value == PlaybackTarget.Speaker("desk") && !handle.playWhenReady
        }
        render()

        fun assertCastError(message: String) {
            composeRule.waitUntil(TEST_TIMEOUT_MS) {
                composeRule.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(message).assertIsDisplayed()
            composeRule.onNodeWithContentDescription("Change audio output", substring = true).performClick()
            composeRule.onNode(hasText(message) and hasAnyAncestor(isDialog())).assertIsDisplayed()
            composeRule.onNodeWithText("Play on").assertIsDisplayed()
            assertEquals(PlaybackTarget.Speaker("desk"), controller.target.value)
            assertFalse(handle.playWhenReady)
            Espresso.pressBack()
            composeRule.onNodeWithText("Play on").assertDoesNotExist()
        }

        network.value = false
        assertCastError("Can’t reach Music Assistant. Is Tailscale on?")
        network.value = true
        awaitUntil("waiting for the connection to recover") { session.connection.value == CastConnectionState.Connected }

        serverAvailable.value = false
        runBlocking { withContext(dispatcher) { fake.dropConnection() } }
        assertCastError("Can’t reach Music Assistant. Is Tailscale on?")
        serverAvailable.value = true
        awaitUntil("waiting for Music Assistant to reconnect") { session.connection.value == CastConnectionState.Connected }

        runBlocking { withContext(dispatcher) { fake.removePlayer("desk") } }
        assertCastError("Selected speaker is unavailable")
        runBlocking { sources.setOfflineMode(true) }
        assertCastError("Casting is unavailable in offline mode")

        runBlocking { sources.setOfflineMode(false) }
        awaitUntil("waiting to reconnect after offline mode") { session.connection.value == CastConnectionState.Connected }
        runBlocking {
            withContext(dispatcher) {
                fake.validToken = "replacement-token"
                fake.dropConnection()
            }
        }
        assertCastError("Casting needs a new token")
    }

    @Test
    fun aSpeakerOnItsTvInputSaysTheInputIsInUseInsteadOfPlayingOn() {
        val fake =
            FakeMusicAssistantApi(
                listOf(
                    MaPlayer(
                        "desk",
                        "Desk",
                        playbackState = MaPlaybackState.Playing,
                        activeSource = "xdynamic-Source1",
                        currentMedia = tvMedia,
                    ),
                ),
            )
        castTo(fake, "desk")

        awaitText("TV in use")
        assertEquals(0, composeRule.onAllNodesWithText("Playing on Desk").fetchSemanticsNodes().size)
        val pauses = runBlocking { withContext(dispatcher) { fake.commands.filter { it.startsWith("player_queues/pause") } } }
        assertEquals(emptyList<String>(), pauses)
    }

    @Test
    fun aSpeakerSwitchedToItsTvInputStillShowsThePausedTrackAndPlayResumesIt() {
        val fake = FakeMusicAssistantApi(listOf(MaPlayer("desk", "Desk")))
        castTo(fake, "desk")
        awaitUntil("waiting for the speaker's queue") {
            controller.castSession
                ?.queue
                ?.value
                ?.queueId == "desk"
        }
        controller.playSong(1, "s1")
        awaitUntil("waiting for the cast track") { controller.state.value.item != null && controller.state.value.isPlaying }
        val title = checkNotNull(controller.state.value.item).title
        awaitText("Playing on Desk")
        awaitText(title)

        runBlocking { withContext(dispatcher) { fake.switchToInput("desk", "xdynamic-Source1", tvMedia) } }

        awaitText("TV in use")
        // Play replaces Pause in the same (debounced) presentation that drops or keeps the track.
        composeRule.waitUntil(TEST_TIMEOUT_MS) {
            composeRule.onAllNodesWithContentDescription("Play").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(title).assertIsDisplayed()
        assertFalse(controller.state.value.isPlaying)
        assertEquals(0, composeRule.onAllNodesWithContentDescription("Pause").fetchSemanticsNodes().size)
        val pauses = runBlocking { withContext(dispatcher) { fake.commands.filter { it.startsWith("player_queues/pause") } } }
        assertEquals(emptyList<String>(), pauses)

        composeRule.onNodeWithContentDescription("Play").performClick()
        awaitUntil("waiting for the queue to resume") {
            runBlocking { withContext(dispatcher) { "player_queues/play_pause desk" in fake.commands } }
        }
    }

    @Test
    fun aFollowerPlayingItsLeadersQueueIsNotOnAnInputUntilTheLeaderIs() {
        val fake =
            FakeMusicAssistantApi(
                listOf(
                    MaPlayer("desk", "Desk", groupMembers = listOf("desk", "shelf"), activeSource = "desk"),
                    MaPlayer("shelf", "Shelf", syncedTo = "desk", activeSource = "desk"),
                ),
            )
        castTo(fake, "shelf")

        awaitText("Playing on Shelf")
        assertEquals(0, composeRule.onAllNodesWithText("in use", substring = true).fetchSemanticsNodes().size)

        runBlocking {
            withContext(dispatcher) {
                fake.updatePlayer("desk") {
                    it.copy(playbackState = MaPlaybackState.Playing, activeSource = "xdynamic-Source1", currentMedia = tvMedia)
                }
            }
        }
        awaitText("TV in use")
    }

    private val tvMedia = MaCurrentMedia(null, "TV", null, null, null, null, null)

    private fun castTo(
        fake: FakeMusicAssistantApi,
        speakerId: String,
    ) {
        setUpState(fake)
        seedAlbum(1)
        runBlocking {
            prefs.setMusicAssistantEnabled(true)
            prefs.setMusicAssistantAccount("wss://example.test/ws", 1, null, FakeMusicAssistantApi.TOKEN)
        }
        val cast = checkNotNull(controller.castSession)
        awaitUntil("waiting for speakers") { cast.players.value.isNotEmpty() && controller.castEnabled.value }
        controller.selectPlaybackTarget(PlaybackTarget.Speaker(speakerId))
        awaitUntil("waiting for the speaker") { controller.target.value == PlaybackTarget.Speaker(speakerId) }
        render()
    }

    private fun awaitText(text: String) {
        composeRule.waitUntil(TEST_TIMEOUT_MS) { composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText(text).assertIsDisplayed()
    }

    @Test
    fun thePickerStaysOpenAfterSelectingTheFirstSpeaker() {
        val fake =
            FakeMusicAssistantApi(
                listOf(
                    MaPlayer("desk", "Desk", canGroupWith = listOf("shelf")),
                    MaPlayer("shelf", "Shelf"),
                ),
            ).apply { settleGroupsImmediately = true }
        setUpState(fake)
        seedAlbum(1)
        runBlocking {
            prefs.setMusicAssistantEnabled(true)
            prefs.setMusicAssistantAccount("wss://example.test/ws", 1, null, FakeMusicAssistantApi.TOKEN)
        }
        val cast = checkNotNull(controller.castSession)
        awaitUntil("waiting for speakers") { cast.players.value.size == 2 && controller.castEnabled.value }
        controller.playAlbum(1, "al1", 0)
        awaitUntil("waiting for phone playback") { handle.playWhenReady }
        render()

        composeRule.onNodeWithContentDescription("Change audio output", substring = true).performClick()
        composeRule.onNodeWithText("Desk").performClick()
        awaitUntil("waiting for speaker selection") { controller.target.value == PlaybackTarget.Speaker("desk") }
        composeRule.waitUntil(TEST_TIMEOUT_MS) {
            composeRule
                .onAllNodes(
                    hasText("Shelf") and
                        androidx.compose.ui.test
                            .isEnabled(),
                ).fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithText("Shelf").performClick()
        awaitUntil("waiting for grouping") { cast.playerSnapshot.value["shelf"]?.syncedTo == "desk" }
        composeRule.onNodeWithText("Play on").assertIsDisplayed()
    }

    @Test
    fun sharedQueueTrackRowShowsItsArtworkIndicatorAndHandlesATap() {
        var played = false
        setUpState()
        composeRule.setContent {
            MaeksterTheme {
                TrackRow(
                    title = "Song",
                    artist = "Artist",
                    artwork = { null },
                    artworkLabel = "Album",
                    isPlaying = true,
                    modifier = Modifier.clickable { played = true },
                )
            }
        }
        composeRule.onNodeWithContentDescription("Playing").assertIsDisplayed()
        composeRule.onNodeWithText("Song").performClick()
        composeRule.runOnIdle { assertEquals(true, played) }
    }

    private fun render() {
        val lyrics =
            LyricsViewModel(
                song = flowOf(null),
                preferences = flowOf(LyricsPreferences()),
                offline = flowOf(true),
                loader = LyricsLoader { _, _, _, _ -> emptyList() },
            )
        composeRule.setContent {
            MaeksterTheme {
                NowPlayingRoute(
                    onBack = {},
                    onQueue = {},
                    onViewAlbum = {},
                    onViewArtist = {},
                    setStar = { _, _, _ -> },
                    controller = controller,
                    libraryRepository = library,
                    downloadRepository = downloads,
                    userPreferences = prefs,
                    lyricsViewModel = lyrics,
                )
            }
        }
    }

    @Test
    fun togglingRepeatRefreshesTheAdjacentArtwork() {
        setUpState()
        seedAlbum(3)
        controller.playAlbum(1, "al1", 0)
        awaitUntil("waiting for the first track") {
            controller.state.value.item
                ?.id == "s1"
        }

        render()
        composeRule.waitUntil(TEST_TIMEOUT_MS) {
            composeRule
                .onAllNodesWithTag(NOW_PLAYING_NEXT_TAG, useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule
            .onNodeWithTag(NOW_PLAYING_PREVIOUS_TAG, useUnmergedTree = true)
            .assertDoesNotExist()

        controller.cycleRepeat()
        assertEquals(RepeatMode.All, controller.state.value.repeat)

        composeRule.waitUntil(TEST_TIMEOUT_MS) {
            composeRule
                .onAllNodesWithTag(NOW_PLAYING_PREVIOUS_TAG, useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }
}
