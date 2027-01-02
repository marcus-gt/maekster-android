package com.subtracks.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.awaitUntil
import com.subtracks.cancelAndJoinBlocking
import com.subtracks.data.audiomuse.MoodRadioResult
import com.subtracks.data.audiomuse.RadioMood
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createTestDatabase
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.download.FakeDownloadEngine
import com.subtracks.data.mix.InstantMix
import com.subtracks.data.mix.SmartShuffle
import com.subtracks.data.model.Album
import com.subtracks.data.model.Artist
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.PinKind
import com.subtracks.data.model.Playlist
import com.subtracks.data.model.PlaylistSong
import com.subtracks.data.model.Song
import com.subtracks.data.model.SongDownload
import com.subtracks.data.model.Source
import com.subtracks.data.model.SubsonicSource
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.security.FakeCredentialStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executors

/**
 * AA-03: the car's Home groups, and that every Home tap leaves the queue tables exactly as the same tap on the phone.
 * Both paths run through one controller and the same player instances, so only the routing differs.
 */
@RunWith(AndroidJUnit4::class)
class AutoHomeTest {
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private lateinit var db: SubtracksDatabase
    private lateinit var prefs: UserPreferences
    private lateinit var sources: SourceRepository
    private lateinit var queues: QueueRepository
    private lateinit var handle: FakePlayerHandle
    private lateinit var controller: PlaybackController
    private lateinit var router: AutoPlayRouter
    private lateinit var smartShuffle: SmartShufflePlayer
    private lateinit var instantMix: InstantMixPlayer
    private lateinit var moodRadio: MoodRadioPlayer

    private val moodsConfigured = MutableStateFlow(false)

    @Before
    fun setUp() {
        db = createTestDatabase()
        prefs = fakeUserPreferences()
        sources =
            SourceRepository(
                db,
                OkHttpClient(),
                prefs,
                ArtworkStore(File(context.cacheDir, "art")),
                FakeCredentialStore(),
                scope = repoScope,
            )
        queues = QueueRepository(db)
        val downloads =
            DownloadRepository(
                db,
                sources,
                FakeDownloadEngine(),
                File(context.cacheDir, "downloads-${System.nanoTime()}"),
                artworkStore = ArtworkStore(File(context.cacheDir, "art")),
                artworkFetcher = { ByteArray(0) },
                scope = repoScope,
            ).also { it.start() }
        handle = FakePlayerHandle()
        controller =
            PlaybackController(
                sources,
                queues,
                FakePlayerConnection(handle),
                downloads,
                scope = controllerScope,
                networkAvailable = MutableStateFlow(true),
            )
        val active = sources::activeSourceIdOnce
        val downloadedOnly = { controller.offline }
        // The same shapes AppModule builds, with fixed results so both paths get the same songs.
        smartShuffle = SmartShufflePlayer.of(SmartShuffle(db.mixDao()), active, downloadedOnly, controller)
        instantMix =
            InstantMixPlayer.of(
                InstantMix(db.mixDao(), { _, _, _ -> emptyList() }, SmartShuffle(db.mixDao())),
                active,
                downloadedOnly,
                { _, _ -> "Artist" },
                controller,
            )
        moodRadio =
            MoodRadioPlayer({ _, _ -> MoodRadioResult.Ready(listOf("s2", "s3")) }, active) { sourceId, songIds, mood ->
                controller.playMix(sourceId, songIds, QueueCollection.forMood(mood))
            }
        val mixes =
            AutoMixes(smartShuffle, instantMix, moodRadio, moodsConfigured = { moodsConfigured })
        router = AutoPlayRouter(db, sources, controller, downloads, queues, mixes)
    }

    @After
    fun tearDown() {
        cancelAndJoinBlocking(controllerScope, repoScope)
        db.close()
        dispatcher.close()
    }

    @Test
    fun everyHomeTapLeavesTheQueueAsTheSameTapOnThePhone() {
        seedLibrary(signedIn = true)
        moodsConfigured.value = true

        // Shuffle mode is on (see reset). A track plays the album from that track, shuffled as on the phone; Play plays it
        // in order, as the album page's Play button.
        assertSame({ controller.playAlbum(1, "al1", 1) }, "song/1/s2/album/al1/1")
        assertSame({ controller.playAlbumInOrder(1, "al1") }, "act/play/album/1/al1")
        assertSame({ controller.playPlaylistInOrder(1, "pl1") }, "act/play/playlist/1/pl1")
        assertSame({ controller.playPlaylist(1, "pl1", 2) }, "song/1/s1/playlist/pl1/2")
        assertSame({ controller.shuffleAlbum(1, "al1") }, "act/shuffle/album/1/al1", shuffled = true)
        assertSame({ controller.shufflePlaylist(1, "pl1") }, "act/shuffle/playlist/1/pl1", shuffled = true)
        assertSame({ controller.shuffleArtist(1, "ar1") }, "act/shuffle/artist/1/ar1", shuffled = true)
        assertSame({ runBlocking { smartShuffle.play() } }, "act/smartshuffle/1", shuffled = true)
        assertSame({ runBlocking { instantMix.playArtistRadio(1, "ar1") } }, "act/radio/artist/1/ar1", shuffled = true)
        assertSame({ runBlocking { moodRadio.play(RadioMood.FOCUS) } }, "act/moodradio/1/focus")
    }

    @Test
    fun aTileFromAnotherServerOrAnUnknownTileStartsNothing() {
        seedLibrary(signedIn = true)
        runBlocking { queues.replace(listOf(queues.albumEntry(1, "al1"))) }
        for (id in listOf(
            "act/smartshuffle/2",
            "act/play/album/2/al1",
            "act/play/album/1/missing",
            // The Queue Builder left the car (AA-03c): its old Play and Last build ids start nothing.
            "act/qb/1/Rock//",
            "act/build/last/1",
            "act/build/genre/1/Rock",
            "act/moodradio/1/focus",
        )) {
            assertTrue(id, runCatching { runBlocking(dispatcher) { router.play(id) { error("published $id") } } }.isFailure)
        }
        assertEquals(
            QueueKindAndRef("Album", "al1"),
            runBlocking {
                queues
                    .snapshot()
                    .entries
                    .single()
                    .entry
                    .let { QueueKindAndRef(it.kind.name, it.refId) }
            },
        )
    }

    @Test
    fun homeShowsTheGroupsInTheOwnersOrderAndHidesMoodsWithoutAudioMuse() {
        seedLibrary(signedIn = true)
        val home = home()
        assertEquals(
            listOf(
                "Pinned" to "playlist/1/pl1",
                "Pinned" to "artist/1/ar1",
                "Recently added" to "album/1/al1",
                "Recently played" to "album/1/al1",
                "Radio" to "act/smartshuffle/1",
                "Radio" to "home/stations",
            ),
            home.map { it.group() to it.mediaId },
        )
        assertEquals(
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM,
            home
                .first { it.mediaId == "act/smartshuffle/1" }
                .mediaMetadata.extras
                ?.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM),
        )

        moodsConfigured.value = true
        assertTrue(AutoPlayRouter.MOOD_RADIO in home().map { it.mediaId })
        assertEquals(listOf("Artist radio"), children("artist/1/ar1").drop(1).take(1).map { it.mediaMetadata.title.toString() })
    }

    @Test
    fun offlineHomeKeepsDownloadedPinsAndTheMixesButDropsTheRecentRowsAndMoods() {
        seedLibrary(signedIn = true)
        moodsConfigured.value = true
        runBlocking { db.downloadDao().upsert(SongDownload(1, "s1", DownloadStatus.Completed)) }
        sources.setOfflineMode(true)
        awaitUntil("offline mode") { controller.offline }
        assertEquals(
            // Both pins have a downloaded song; the album rows and mood tiles need the network.
            listOf("playlist/1/pl1", "artist/1/ar1", "act/smartshuffle/1", "home/stations"),
            home().map { it.mediaId },
        )
    }

    @Test
    fun theCarHasNoQueueBuilderTabOrPages() {
        seedLibrary(signedIn = true)
        moodsConfigured.value = true
        // AA-03c: picking needs toggles on one screen, which the car's browse screens cannot show, so the tab is gone.
        assertEquals(listOf(AutoPlayRouter.HOME, AutoPlayRouter.LIBRARY), children(AutoPlayRouter.ROOT).map { it.mediaId })
        // A car that cached the old tab or a page gets nothing back.
        for (id in listOf("queuebuilder", "qb/1/Rock//", "act/qb/1/Rock//", "act/build/last/1")) {
            assertEquals(id, emptyList<MediaItem>(), children(id))
            assertEquals(id, null, item(id))
        }
    }

    @Test
    fun withoutAUsableServerHomeOnlyAsksToOpenThePhone() {
        seedLibrary(signedIn = false)
        assertEquals(listOf("setup"), home().map { it.mediaId })
        assertEquals(false, home().single().mediaMetadata.isPlayable)
    }

    private data class QueueKindAndRef(
        val kind: String,
        val refId: String,
    )

    private data class QueueState(
        val entries: List<Triple<String, String, Long>>,
        val label: String?,
        val cursor: Long,
        val shuffled: Boolean,
        val size: Long,
    )

    private fun queueState(sorted: Boolean): QueueState =
        runBlocking {
            val snapshot = queues.snapshot()
            val entries = snapshot.entries.map { Triple(it.entry.kind.name, it.entry.refId, it.entry.sourceId) }
            QueueState(
                if (sorted) entries.sortedBy { it.second } else entries,
                queues.sourceLabel(),
                queues.cursor(),
                snapshot.shuffled,
                snapshot.size,
            )
        }

    /**
     * Runs [phone] and then the car's [mediaId] and compares the queue tables. Shuffled and mixed queues are random, so
     * then the entries are compared as a set (the seed differs; its presence does not).
     */
    private fun assertSame(
        phone: () -> Unit,
        mediaId: String,
        shuffled: Boolean = false,
    ) {
        reset()
        val windows = handle.operations.count { it.startsWith("setWindow") }
        phone()
        awaitUntil("the phone's $mediaId") { handle.operations.count { it.startsWith("setWindow") } > windows }
        val expected = queueState(shuffled)
        reset()
        var published = 0
        runBlocking(dispatcher) { router.play(mediaId) { published++ } }
        assertEquals(mediaId, 1, published)
        assertEquals(mediaId, expected, queueState(shuffled))
    }

    /** Something else queued, with shuffle mode on, before each tap. */
    private fun reset() =
        runBlocking {
            queues.replace(listOf(queues.songEntry(1, "s1")))
            queues.setShuffle(42L)
        }

    private fun home(): List<MediaItem> = children(AutoPlayRouter.HOME)

    private fun children(parent: String): List<MediaItem> = runBlocking { router.children(context, parent) }

    private fun item(mediaId: String): MediaItem? = runBlocking { router.item(context, mediaId) }

    private fun MediaItem.group(): String? = mediaMetadata.extras?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE)

    private fun seedLibrary(signedIn: Boolean) {
        runBlocking {
            db.sourcesDao().upsertSource(Source(1, "home", "http://127.0.0.1:9", isActive = true, createdAt = 0))
            if (signedIn) db.sourcesDao().upsertSubsonicSource(SubsonicSource(1, "driver", "", useTokenAuth = false))
            val library = db.libraryDao()
            library.upsertArtists(listOf(Artist(1, "ar1", "Artist", albumCount = 1, starred = null)))
            library.upsertAlbums(listOf(Album(1, "al1", "ar1", "Record", "Artist", 1, "cv1", null, 1995, null, 3, played = 10)))
            library.upsertSongs(
                (1..3).map { Song(1, "s$it", "al1", "ar1", "Song $it", "Record", "Artist", 200, it.toLong(), 1, null) },
            )
            library.upsertPlaylists(listOf(Playlist(1, "pl1", "Mix", comment = null, coverArt = null, songCount = 3, created = 0)))
            library.upsertPlaylistSongs(
                listOf(PlaylistSong(1, "pl1", "s3", 0), PlaylistSong(1, "pl1", "s2", 1), PlaylistSong(1, "pl1", "s1", 2)),
            )
            db.pinDao().pin(1, PinKind.Playlist, "pl1")
            db.pinDao().pin(1, PinKind.Artist, "ar1")
        }
        if (signedIn) awaitUntil("the active source") { sources.activeSource.value == 1L }
    }
}
