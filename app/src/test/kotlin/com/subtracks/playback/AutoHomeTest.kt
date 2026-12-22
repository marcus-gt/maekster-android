package com.subtracks.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.awaitUntil
import com.subtracks.cancelAndJoinBlocking
import com.subtracks.data.audiomuse.MoodRadioResult
import com.subtracks.data.audiomuse.QueueBuilderMood
import com.subtracks.data.audiomuse.RadioMood
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createTestDatabase
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.download.FakeDownloadEngine
import com.subtracks.data.mix.InstantMix
import com.subtracks.data.mix.QueueBuilderBuild
import com.subtracks.data.mix.QueueBuilderColumn
import com.subtracks.data.mix.QueueBuilderIndex
import com.subtracks.data.mix.QueueBuilderPicks
import com.subtracks.data.mix.QueueBuilderSelection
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
import com.subtracks.widget.DecadeGroup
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
    private lateinit var queueBuilder: QueueBuilderPlayer
    private lateinit var smartShuffle: SmartShufflePlayer
    private lateinit var instantMix: InstantMixPlayer
    private lateinit var moodRadio: MoodRadioPlayer

    private val moodsConfigured = MutableStateFlow(false)
    private val builtPicks = MutableStateFlow<QueueBuilderPicks?>(null)
    private val builds = mutableListOf<Pair<QueueBuilderSelection, Int>>()
    private var index = QueueBuilderIndex()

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
        // The same shapes AppModule builds, with fixed builds so both paths get the same songs.
        queueBuilder =
            QueueBuilderPlayer(
                { _, selection, length, _ ->
                    builds += selection to length
                    QueueBuilderBuild(listOf("s3", "s1"))
                },
                active,
                downloadedOnly,
                { sourceId, songIds -> controller.playMix(sourceId, songIds, QueueCollection.QueueBuilder) },
                { _, built -> builtPicks.value = built },
            )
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
            AutoMixes(
                queueBuilder,
                smartShuffle,
                instantMix,
                moodRadio,
                index = { _, _ -> index },
                picks = { flowOf(QueueBuilderPicks(length = 35)) },
                builtPicks = { builtPicks },
                moodsConfigured = { moodsConfigured },
            )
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
        index = QueueBuilderIndex(listOf(QueueBuilderColumn("Rock", 3, emptyList())), mapOf(1990 to 3L))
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

        // Queue Builder Play: every pick on the page with the remembered length (35), as the widget builds it.
        val picked = QueueBuilderSelection(mains = setOf("Rock"), decades = setOf(1990), moods = setOf(QueueBuilderMood.HAPPY))
        builds.clear()
        assertSame({ runBlocking { queueBuilder.play(picked, 35) } }, "act/qb/1/Rock/${DecadeGroup.Nineties.name}/happy")
        assertSame({ runBlocking { queueBuilder.play(QueueBuilderSelection(decades = setOf(1990)), 35) } }, "act/qb/1//Nineties/")
        assertEquals(List(2) { picked to 35 } + List(2) { QueueBuilderSelection(decades = setOf(1990)) to 35 }, builds)
        // Last build rebuilds what the last queue was built from, its own length included.
        builtPicks.value = QueueBuilderPicks(QueueBuilderSelection(mains = setOf("Rock")), 60)
        builds.clear()
        assertSame({ runBlocking { queueBuilder.play(QueueBuilderSelection(mains = setOf("Rock")), 60) } }, "act/build/last/1")
        assertEquals(List(2) { QueueBuilderSelection(mains = setOf("Rock")) to 60 }, builds)
    }

    @Test
    fun aTileFromAnotherServerOrAnUnknownTileStartsNothing() {
        seedLibrary(signedIn = true)
        runBlocking { queues.replace(listOf(queues.albumEntry(1, "al1"))) }
        for (id in listOf(
            "act/smartshuffle/2",
            "act/play/album/2/al1",
            "act/play/album/1/missing",
            "act/qb/1/Jazz//",
            "act/qb/2/Rock//",
            "act/qb/1///",
            "act/qb/1/Rock//sleepy",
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
        index = QueueBuilderIndex(listOf(QueueBuilderColumn("Rock", 3, emptyList())), mapOf(1990 to 3L))
        builtPicks.value = QueueBuilderPicks()
        val home = home()
        // Queue Builder has its own tab now.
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
        index = QueueBuilderIndex(listOf(QueueBuilderColumn("Rock", 1, emptyList())))
        runBlocking { db.downloadDao().upsert(SongDownload(1, "s1", DownloadStatus.Completed)) }
        sources.setOfflineMode(true)
        awaitUntil("offline mode") { controller.offline }
        assertEquals(
            // Both pins have a downloaded song; the album rows and mood tiles need the network.
            listOf("playlist/1/pl1", "artist/1/ar1", "act/smartshuffle/1", "home/stations"),
            home().map { it.mediaId },
        )
        // The Queue Builder keeps its genres (downloads only) but drops the moods.
        assertEquals(listOf("qb/1/Rock//"), children(AutoPlayRouter.QUEUE_BUILDER).map { it.mediaId })
    }

    @Test
    fun queueBuilderTabPicksLikeTheWidgetAndPlaysEveryPick() {
        seedLibrary(signedIn = true)
        index =
            QueueBuilderIndex(
                listOf(QueueBuilderColumn("Rock", 3, emptyList()), QueueBuilderColumn("R&B, Soul", 2, emptyList())),
                mapOf(1990 to 3L, 1970 to 1L),
            )
        moodsConfigured.value = true

        // Nothing picked: no Play, only the chips, in the widget's order. Each chip opens the page with that chip picked.
        val start = children(AutoPlayRouter.QUEUE_BUILDER)
        val rock = "qb/1/Rock//"
        val soul = "qb/1/R%26B%2C%20Soul//"
        assertEquals(
            listOf(rock, soul, "qb/1//Nineties/", "qb/1//Seventies/") + QueueBuilderMood.entries.map { "qb/1///${it.wireName}" },
            start.map { it.mediaId },
        )
        assertEquals(listOf("Genres", "Genres", "Decades", "Decades"), start.take(4).map { it.group() })
        assertTrue(start.none { it.mediaMetadata.isPlayable == true })

        // Two picks: Play first, titled with them; picked chips carry the check and toggle back off.
        val page = children("qb/1/R%26B%2C%20Soul/Nineties/")
        assertEquals("act/qb/1/R%26B%2C%20Soul/Nineties/", page.first().mediaId)
        assertEquals(
            "R&B, Soul · 90s",
            page
                .first()
                .mediaMetadata.title
                .toString(),
        )
        assertEquals(AutoArtUris.icon(context, AutoIcon.BuildPlay), page.first().mediaMetadata.artworkUri)
        assertEquals(true, page.first().mediaMetadata.isPlayable)
        val soulChip = page.first { it.mediaMetadata.title.toString() == "R&B, Soul" }
        assertEquals("qb/1//Nineties/", soulChip.mediaId)
        assertEquals(AutoArtUris.icon(context, AutoIcon.Picked), soulChip.mediaMetadata.artworkUri)
        assertEquals("qb/1/R%26B%2C%20Soul,Rock/Nineties/", page.first { it.mediaMetadata.title.toString() == "Rock" }.mediaId)
        assertEquals(
            AutoArtUris.icon(context, AutoIcon.Genres),
            page
                .first {
                    it.mediaMetadata.title.toString() == "Rock"
                }.mediaMetadata.artworkUri,
        )

        // The car asks for single items by id too.
        assertEquals("R&B, Soul · 90s", item("qb/1/R%26B%2C%20Soul/Nineties/")?.mediaMetadata?.title.toString())
        assertEquals(page.first().mediaId, item("act/qb/1/R%26B%2C%20Soul/Nineties/")?.mediaId)
        assertEquals(null, item("qb/2/Rock//"))
        assertEquals(emptyList<MediaItem>(), children("qb/2/Rock//"))

        // Play builds every pick at once with the remembered length and remembers it; then Last build leads the empty page.
        builds.clear()
        runBlocking(dispatcher) { router.play("act/qb/1/R%26B%2C%20Soul/Nineties/") { } }
        assertEquals(listOf(QueueBuilderSelection(mains = setOf("R&B, Soul"), decades = setOf(1990)) to 35), builds)
        assertEquals(QueueBuilderPicks(QueueBuilderSelection(mains = setOf("R&B, Soul"), decades = setOf(1990)), 35), builtPicks.value)
        assertEquals("act/build/last/1", children(AutoPlayRouter.QUEUE_BUILDER).first().mediaId)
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
