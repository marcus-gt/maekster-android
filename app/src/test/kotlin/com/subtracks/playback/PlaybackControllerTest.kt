package com.subtracks.playback

import android.content.Context
import android.content.res.Resources
import androidx.media3.common.PlaybackException
import androidx.room3.useWriterConnection
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.R
import com.subtracks.TEST_TIMEOUT_MS
import com.subtracks.UiMessage
import com.subtracks.awaitUntil
import com.subtracks.cancelAndJoinBlocking
import com.subtracks.data.db.SongListSpec
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createTestDatabase
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.download.FakeDownloadEngine
import com.subtracks.data.model.Album
import com.subtracks.data.model.Artist
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.Playlist
import com.subtracks.data.model.PlaylistSong
import com.subtracks.data.model.QueueEntry
import com.subtracks.data.model.QueueKind
import com.subtracks.data.model.Song
import com.subtracks.data.model.SongDownload
import com.subtracks.data.model.Source
import com.subtracks.data.musicassistant.CastQueueMapper
import com.subtracks.data.musicassistant.CastSession
import com.subtracks.data.musicassistant.FakeMusicAssistantApi
import com.subtracks.data.musicassistant.MaCurrentMedia
import com.subtracks.data.musicassistant.MaPlaybackState
import com.subtracks.data.musicassistant.MaPlayer
import com.subtracks.data.musicassistant.MaQueueOption
import com.subtracks.data.net.NetworkMode
import com.subtracks.data.prefs.SongSort
import com.subtracks.data.prefs.StarredFilter
import com.subtracks.data.prefs.StreamQuality
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.security.FakeCredentialStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
class PlaybackControllerTest {
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val extraScopes = mutableListOf<CoroutineScope>()

    private lateinit var db: SubtracksDatabase
    private lateinit var prefs: UserPreferences
    private lateinit var networkMode: MutableStateFlow<NetworkMode>
    private lateinit var sources: SourceRepository
    private lateinit var queues: QueueRepository
    private lateinit var downloads: DownloadRepository
    private lateinit var downloadsDir: File
    private lateinit var handle: FakePlayerHandle
    private lateinit var connection: FakePlayerConnection
    private lateinit var controller: PlaybackController
    private val messages = CopyOnWriteArrayList<String>()
    private val castUiMessages = CopyOnWriteArrayList<UiMessage>()
    private var autoplayGenerate: suspend () -> List<String> = { emptyList() }
    private val autoplaySeeds = CopyOnWriteArrayList<Pair<String, Boolean>>()
    private var builtRefill: suspend () -> List<String> = { emptyList() }
    private val builtRefillExclusions = CopyOnWriteArrayList<Set<String>>()
    private val networkAvailable = MutableStateFlow(true)
    private lateinit var resources: Resources

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        resources = context.resources
        db = createTestDatabase()
        prefs = fakeUserPreferences()
        networkMode = MutableStateFlow(NetworkMode.Wifi)
        sources =
            SourceRepository(
                db,
                OkHttpClient(),
                prefs,
                ArtworkStore(File(context.cacheDir, "art")),
                FakeCredentialStore(),
                networkMode = networkMode,
                scope = repoScope,
            )
        queues = QueueRepository(db)
        downloadsDir = File(context.cacheDir, "downloads-${System.nanoTime()}")
        downloads =
            DownloadRepository(
                db,
                sources,
                FakeDownloadEngine(),
                downloadsDir,
                artworkStore = ArtworkStore(File(context.cacheDir, "art")),
                artworkFetcher = { ByteArray(0) },
                scope = repoScope,
            ).also { it.start() }
        handle = FakePlayerHandle()
        connection = FakePlayerConnection(handle)
        controller =
            PlaybackController(
                sources,
                queues,
                connection,
                downloads,
                showMessage = { messages += it.resolve(resources) },
                scope = controllerScope,
                networkAvailable = networkAvailable,
                autoplayPreference = prefs.autoplaySimilar(),
                autoplayFactory = { enabled ->
                    AutoplayRefill(queues, db.mixDao(), { _, seed, downloadedOnly ->
                        autoplaySeeds += seed to downloadedOnly
                        autoplayGenerate()
                    }, enabled, sources::activeSourceIdOnce)
                },
                builtQueueRefill = { _, excluded, _, _ ->
                    builtRefillExclusions += excluded
                    builtRefill()
                },
            )
    }

    @After
    fun tearDown() {
        cancelAndJoinBlocking(controllerScope, repoScope, *extraScopes.toTypedArray())
        db.close()
        dispatcher.close()
    }

    private fun castController(fake: FakeMusicAssistantApi): PlaybackController {
        val scope = CoroutineScope(SupervisorJob() + dispatcher).also { extraScopes += it }
        val session =
            CastSession(
                api = fake,
                settings = prefs.musicAssistant(),
                activeSourceId = sources.activeSourceId(),
                offline = sources.offline,
                networkAvailable = networkAvailable,
                decryptToken = { it },
                scope = scope,
                mapper = CastQueueMapper(db.queueDao()::visibleSongs, { _, _ -> null }),
                nowMs = { System.nanoTime() / 1_000_000 },
            )
        return PlaybackController(
            sources,
            queues,
            connection,
            downloads,
            showMessage = {
                messages += it.resolve(resources)
                castUiMessages += it
            },
            scope = scope,
            castSession = session,
            castPreferences = prefs,
        ).also { session.setForeground(true) }
    }

    @Test
    fun selectingAnIdleSpeakerOnlySelectsItAndEmptyQueueDoesNotRestore() {
        seedAlbum(20, sourceId = 1)
        runBlocking {
            prefs.setMusicAssistantEnabled(true)
            prefs.setMusicAssistantAccount("wss://example.test/ws", 1, null, "fake-token")
        }
        val fake = FakeMusicAssistantApi(listOf(MaPlayer("speaker", "Desk")), validToken = "fake-token")
        val casting = castController(fake)
        await {
            casting.castEnabled.value && casting.castSession
                ?.players
                ?.value
                ?.isNotEmpty() == true
        }
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { casting.state.value.speakerName == "Desk" && casting.castSession?.queue?.value != null }
        assertNull(casting.state.value.item)
        assertTrue("player_queues/get speaker" in fake.commands)
        assertFalse(fake.commands.any { it.startsWith("player_queues/pause ") || it.startsWith("player_queues/play_media ") })
        assertEquals("speaker", runBlocking { prefs.musicAssistantSpeaker().first() })

        cancelAndJoinBlocking(extraScopes.last())
        val restored = castController(fake)
        await { runBlocking { prefs.musicAssistantSpeaker().first() } == null }
        assertEquals(PlaybackTarget.Phone, restored.target.value)
    }

    @Test
    fun castingAnAlbumFromTheMiddleResolvesTheStartItemAndKeepsThePhoneQueue() {
        seedAlbum(5, sourceId = 1)
        val fake = FakeMusicAssistantApi(listOf(MaPlayer("speaker")), "fake-token")
        fake.albums["al1"] = (1..5).map { "s$it" }
        runBlocking {
            prefs.setMusicAssistantEnabled(true)
            prefs.setMusicAssistantAccount("wss://example.test/ws", 1, null, "fake-token")
            queues.replace(listOf(queues.songEntry(1, "s1")))
        }
        val casting = castController(fake)
        await {
            casting.castEnabled.value && casting.castSession
                ?.players
                ?.value
                ?.isNotEmpty() == true
        }
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { casting.target.value == PlaybackTarget.Speaker("speaker") }

        casting.playAlbum(1, "al1", 2)
        await {
            casting.state.value.item
                ?.id == "s3"
        }
        assertTrue("music/item_by_uri opensubsonic://track/s3" in fake.commands)
        assertTrue("player_queues/play_media speaker opensubsonic://album/al1 replace library://track/s3 false" in fake.commands)
        assertEquals(
            "s1",
            runBlocking {
                queues
                    .snapshot()
                    .entries
                    .single()
                    .entry.refId
            },
        )
        assertEquals(0, handle.itemCount)

        casting.playAlbum(1, "al1", 0)
        await {
            casting.state.value.item
                ?.id == "s1"
        }
        assertTrue("player_queues/play_media speaker opensubsonic://album/al1 replace false" in fake.commands)
        casting.shuffleAlbum(1, "al1")
        await { casting.state.value.shuffle }
        assertTrue("player_queues/play_media speaker opensubsonic://album/al1 replace true" in fake.commands)
    }

    @Test
    fun selectingAnotherSpeakerTransfersTheQueueAndPosition() {
        val (casting, fake) = castFixture(MaPlayer("speaker"), MaPlayer("destination"))
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await {
            casting.castSession
                ?.queue
                ?.value
                ?.queueId == "speaker"
        }
        casting.playSongs(1, listOf("s1", "s2", "s3"), startIndex = 1, shuffled = false)
        await {
            casting.state.value.item
                ?.id == "s2"
        }
        casting.seekTo(12_000)
        await {
            casting.castSession
                ?.queue
                ?.value
                ?.elapsedTime == 12.0
        }

        casting.selectPlaybackTarget(PlaybackTarget.Speaker("destination"))

        await {
            casting.state.value.item
                ?.id == "s2" && casting.castSession
                ?.queue
                ?.value
                ?.queueId == "destination"
        }
        assertTrue("player_queues/transfer speaker destination true" in fake.commands)
        assertEquals(
            12.0,
            casting.castSession
                ?.queue
                ?.value
                ?.elapsedTime,
        )
        assertTrue(casting.state.value.isPlaying)
        assertEquals(0, runBlocking { fake.queue("speaker").items })
    }

    @Test
    fun movingAGroupedQueueCanSeparateItsFormerMembers() {
        val (casting, fake) =
            castFixture(
                MaPlayer("leader", groupMembers = listOf("leader", "speaker")),
                MaPlayer("speaker", syncedTo = "leader"),
                MaPlayer("destination"),
            )
        fake.settleGroupsImmediately = true
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await {
            casting.castSession
                ?.queue
                ?.value
                ?.queueId == "leader"
        }
        casting.playSong(1, "s1")
        await {
            casting.state.value.item
                ?.id == "s1"
        }

        casting.selectPlaybackTarget(PlaybackTarget.Speaker("destination"))

        await {
            casting.castSession
                ?.queue
                ?.value
                ?.queueId == "destination" &&
                casting.castSession.playerSnapshot.value["speaker"]
                    ?.syncedTo == null
        }
        assertTrue("player_queues/transfer leader destination true" in fake.commands)
        assertEquals(
            "s1",
            casting.state.value.item
                ?.id,
        )
        assertTrue(runBlocking { fake.player("leader").groupMembers.isEmpty() })
    }

    @Test
    fun movingToAFollowingSpeakerWaitsUntilItsOwnQueueCanPlay() {
        val (casting, fake) =
            castFixture(
                MaPlayer("speaker", groupMembers = listOf("speaker", "destination")),
                MaPlayer("destination", syncedTo = "speaker"),
            )
        val session = checkNotNull(casting.castSession)
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { session.queue.value?.queueId == "speaker" }
        casting.playSong(1, "s1")
        await {
            casting.state.value.item
                ?.id == "s1"
        }

        casting.selectPlaybackTarget(PlaybackTarget.Speaker("destination"))
        await {
            session.playerSnapshot.value["speaker"]
                ?.groupMembers
                ?.isEmpty() == true
        }
        runBlocking {
            withContext(dispatcher) {
                assertFalse(fake.commands.any { it.startsWith("player_queues/transfer ") })
                fake.settleGroupChanges()
            }
        }

        await {
            session.queue.value?.queueId == "destination" && casting.state.value.item
                ?.id == "s1"
        }
        assertEquals(PlaybackTarget.Speaker("destination"), casting.target.value)
    }

    @Test
    fun movingGroupedSpeakersWaitsForTheOldGroupToReleaseThem() {
        val (casting, fake) =
            castFixture(
                MaPlayer("speaker", groupMembers = listOf("speaker", "member")),
                MaPlayer("member", syncedTo = "speaker"),
                MaPlayer("destination", canGroupWith = listOf("member")),
            )
        val session = checkNotNull(casting.castSession)
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { session.queue.value?.queueId == "speaker" }
        casting.playSong(1, "s1")
        await {
            casting.state.value.item
                ?.id == "s1"
        }

        casting.selectPlaybackTarget(PlaybackTarget.Speaker("destination"), moveGroupMembers = true)
        await {
            session.queue.value?.queueId == "destination" &&
                session.playerSnapshot.value["speaker"]
                    ?.groupMembers
                    ?.isEmpty() == true
        }
        runBlocking {
            withContext(dispatcher) {
                assertEquals("speaker", session.playerSnapshot.value["member"]?.syncedTo)
                assertFalse(fake.commands.any { it.startsWith("players/cmd/set_members destination ") })
                fake.settleGroupChanges()
            }
        }
        await { session.playerSnapshot.value["destination"]?.groupMembers == listOf("destination", "member") }
        runBlocking { withContext(dispatcher) { fake.settleGroupChanges() } }
        await { session.playerSnapshot.value["member"]?.syncedTo == "destination" }
        assertEquals(
            "s1",
            casting.state.value.item
                ?.id,
        )
    }

    private fun castFixture(vararg players: MaPlayer): Pair<PlaybackController, FakeMusicAssistantApi> {
        seedAlbum(5, sourceId = 1)
        runBlocking {
            prefs.setMusicAssistantEnabled(true)
            prefs.setMusicAssistantAccount("wss://example.test/ws", 1, null, "fake-token")
        }
        val fake = FakeMusicAssistantApi(players.toList().ifEmpty { listOf(MaPlayer("speaker")) }, "fake-token")
        val casting = castController(fake)
        await {
            casting.castEnabled.value && casting.castSession
                ?.players
                ?.value
                ?.isNotEmpty() == true
        }
        return casting to fake
    }

    @Test
    fun castPlayAndEnqueueUseBoundedBatchesAndExplicitOptions() {
        val (casting, fake) = castFixture(MaPlayer("speaker", activeSource = "Aux"))
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { casting.castSession?.queue?.value != null }
        val ids = List(503) { "s${it % 5 + 1}" }
        casting.playSongs(1, ids, startIndex = 1, shuffled = false)
        await {
            casting.castSession
                ?.queue
                ?.value
                ?.items == 502
        }

        val requested = ids.drop(1)
        val first = requested.take(500).joinToString(",") { "opensubsonic://track/$it" }
        val rest = requested.drop(500).joinToString(",") { "opensubsonic://track/$it" }
        assertEquals(
            listOf(
                "player_queues/play_media speaker $first replace false",
                "player_queues/play_media speaker $rest add",
            ),
            fake.commands.filter { it.startsWith("player_queues/play_media ") },
        )
        await {
            casting.state.value.item
                ?.id == "s2"
        }
        casting.playNext(1, QueueKind.Song, "s4")
        await {
            casting.castSession
                ?.queue
                ?.value
                ?.items == 503
        }
        casting.addToQueue(1, QueueKind.Song, "s5")
        await {
            casting.castSession
                ?.queue
                ?.value
                ?.items == 504
        }
        assertEquals(
            listOf(
                "player_queues/play_media speaker opensubsonic://track/s4 next",
                "player_queues/play_media speaker opensubsonic://track/s5 add",
            ),
            fake.commands.filter { it.startsWith("player_queues/play_media ") }.takeLast(2),
        )

        casting.playSongs(1, (1..5).map { "s$it" }, startIndex = 0, shuffled = true)
        await {
            casting.castSession
                ?.queue
                ?.value
                ?.items == 5
        }
        val shuffled = fake.commands.filter { it.startsWith("player_queues/play_media ") }.drop(4)
        assertTrue(shuffled.first().endsWith(" replace false"))
        assertEquals(
            (1..5).map { "opensubsonic://track/s$it" }.toSet(),
            shuffled.flatMap { it.split(" ")[2].split(",") }.toSet(),
        )
    }

    @Test
    fun selectingASpeakerTransfersThePlayingPhoneFromItsCursorWithUpNext() {
        val (casting, fake) = castFixture()
        casting.playSongs(1, listOf("s1", "s2", "s3"), startIndex = 1, shuffled = false)
        await {
            casting.state.value.item
                ?.id == "s2" && handle.isPlaying
        }
        casting.playNext(1, QueueKind.Song, "s5")
        await { "s5" in handle.itemIds() }
        runBlocking { withContext(dispatcher) { handle.positionMs = 18_500L } }
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { casting.target.value == PlaybackTarget.Speaker("speaker") && !handle.playWhenReady }
        assertEquals(
            listOf(
                "player_queues/play_media speaker opensubsonic://track/s2,opensubsonic://track/s5,opensubsonic://track/s3 replace false",
                "player_queues/seek speaker 18",
            ),
            fake.commands.filter { it.startsWith("player_queues/play_media ") || it.startsWith("player_queues/seek ") },
        )
        assertEquals(1L, runBlocking { queues.snapshot().upNextSize })
    }

    @Test
    fun selectingASpeakerReplacesItsOldQueueEvenWhileThePhoneIsBuffering() {
        val (casting, fake) = castFixture()
        casting.playSong(1, "s3")
        await { handle.isPlaying && handle.currentItem?.id == "s3" }
        runBlocking {
            withContext(dispatcher) {
                fake.playMedia("speaker", listOf("opensubsonic://track/s1"), MaQueueOption.Replace)
                handle.startBuffering()
            }
        }
        assertFalse(handle.isPlaying)
        assertTrue(handle.playWhenReady)

        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))

        await { casting.target.value == PlaybackTarget.Speaker("speaker") }
        assertTrue(fake.commands.any { it.startsWith("player_queues/play_media speaker opensubsonic://track/s3 replace") })
        await {
            casting.state.value.item
                ?.id == "s3"
        }
        assertFalse(handle.playWhenReady)
    }

    @Test
    fun selectingASpeakerWithNoPhonePlaybackPausesItsExistingMusic() {
        val (casting, fake) = castFixture()
        runBlocking {
            withContext(dispatcher) {
                fake.playMedia("speaker", listOf("opensubsonic://track/s1"), MaQueueOption.Replace)
            }
        }

        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))

        await { casting.target.value == PlaybackTarget.Speaker("speaker") }
        assertTrue("player_queues/pause speaker" in fake.commands)
        assertEquals(MaPlaybackState.Paused, runBlocking { withContext(dispatcher) { fake.queue("speaker").state } })
    }

    @Test
    fun switchingBackKeepsTheSpeakerOrderAndPositionAcrossPagesAndSkipsMissingSongs() {
        val (casting, fake) = castFixture()
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { casting.castSession?.queue?.value != null }
        val ids = List(200) { "s5" } + listOf("missing", "s3", "s1", "s3")
        runBlocking {
            withContext(dispatcher) {
                fake.playMedia("speaker", ids.map { "opensubsonic://track/$it" }, MaQueueOption.Replace, null, null)
                fake.setShuffle("speaker", true)
                fake.playIndex("speaker", 201)
                fake.seek("speaker", 12)
                fake.commands.clear()
            }
        }

        casting.selectPlaybackTarget(PlaybackTarget.Phone)
        await { casting.target.value == PlaybackTarget.Phone && handle.isPlaying }
        assertEquals(
            listOf(
                "player_queues/pause speaker",
                "player_queues/get speaker",
                "player_queues/items speaker 200 0",
                "player_queues/items speaker 4 200",
            ),
            fake.commands.toList(),
        )
        assertEquals("s3", handle.currentItem?.id)
        assertEquals(12_000L, handle.currentPositionMs)
        runBlocking {
            val snapshot = queues.snapshot()
            assertEquals(ids.filterNot { it == "missing" }, snapshot.entries.map { it.entry.refId })
            assertEquals(200L, queues.cursor())
            assertEquals(12_000L, queues.cursorPositionMs())
            assertEquals(false, snapshot.shuffled)
            assertNull(prefs.musicAssistantSpeaker().first())
        }
        assertEquals(1, castUiMessages.single().quantity)
    }

    @Test
    fun restoredIdleGroupReturnsToThePhoneWithoutStartingOrReplacingItsQueue() {
        val (casting, fake) =
            castFixture(
                MaPlayer("leader", groupMembers = listOf("leader", "speaker")),
                MaPlayer("speaker", syncedTo = "leader"),
            )
        fake.settleGroupsImmediately = true
        runBlocking { queues.replace(listOf(queues.songEntry(1, "s1"))) }
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { runBlocking { prefs.musicAssistantIdle("speaker") != null } }

        cancelAndJoinBlocking(extraScopes.last())
        runBlocking {
            val checkpoint = checkNotNull(prefs.musicAssistantIdle("speaker"))
            prefs.setMusicAssistantIdle("speaker", checkpoint.first to 1L)
        }

        val restored = castController(fake)
        await { restored.target.value == PlaybackTarget.Phone && runBlocking { prefs.musicAssistantSpeaker().first() == null } }
        assertFalse(handle.playWhenReady)
        assertTrue("players/cmd/set_members leader  speaker" in fake.commands)
        runBlocking {
            assertNull(prefs.musicAssistantIdle("speaker"))
            assertEquals(
                "s1",
                queues
                    .snapshot()
                    .entries
                    .single()
                    .entry.refId,
            )
        }
    }

    @Test
    fun switchingBackFromAGroupResumesAfterItsMembersDetach() {
        val (casting, fake) =
            castFixture(
                MaPlayer("leader", groupMembers = listOf("leader", "speaker", "member")),
                MaPlayer("speaker", syncedTo = "leader"),
                MaPlayer("member", syncedTo = "leader"),
                MaPlayer("other-leader", groupMembers = listOf("other-leader", "other-member")),
                MaPlayer("other-member", syncedTo = "other-leader"),
            )
        val session = checkNotNull(casting.castSession)
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { session.queue.value?.queueId == "leader" }
        runBlocking {
            withContext(dispatcher) {
                fake.playMedia("leader", listOf("opensubsonic://track/s2"), MaQueueOption.Replace, null, null)
                fake.seek("leader", 12)
                fake.commands.clear()
            }
        }

        casting.selectPlaybackTarget(PlaybackTarget.Phone)

        val dissolve = "players/cmd/set_members leader  speaker,member"
        await { dissolve in fake.commands || casting.target.value == PlaybackTarget.Phone }
        assertTrue(dissolve in fake.commands)
        runBlocking {
            withContext(dispatcher) {
                assertEquals(PlaybackTarget.Speaker("speaker"), casting.target.value)
                assertFalse(handle.playWhenReady)
                assertTrue(fake.commands.indexOf("player_queues/pause leader") in 0 until fake.commands.indexOf(dissolve))
                assertTrue(fake.commands.indexOf("player_queues/items leader 1 0") in 0 until fake.commands.indexOf(dissolve))
                fake.settleGroupChanges()
            }
        }

        await { casting.target.value == PlaybackTarget.Phone && handle.isPlaying }
        assertEquals("s2", handle.currentItem?.id)
        assertEquals(12_000L, handle.currentPositionMs)
        assertNull(
            session.playerSnapshot.value
                .getValue("speaker")
                .syncedTo,
        )
        assertNull(
            session.playerSnapshot.value
                .getValue("member")
                .syncedTo,
        )
        assertEquals(
            "other-leader",
            session.playerSnapshot.value
                .getValue("other-member")
                .syncedTo,
        )
    }

    @Test
    fun switchingBackWhenTheCurrentTrackIsMissingStartsTheNextTrackFromZero() {
        val (casting, fake) = castFixture()
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { casting.castSession?.queue?.value != null }
        runBlocking {
            withContext(dispatcher) {
                fake.playMedia(
                    "speaker",
                    listOf("s1", "missing", "s2").map { "opensubsonic://track/$it" },
                    MaQueueOption.Replace,
                    null,
                    null,
                )
                fake.playIndex("speaker", 1)
                fake.seek("speaker", 12)
            }
        }

        casting.selectPlaybackTarget(PlaybackTarget.Phone)
        await { handle.isPlaying }
        assertEquals("s2", handle.currentItem?.id)
        assertEquals(0L, handle.currentPositionMs)
        assertEquals(1, castUiMessages.single().quantity)
    }

    @Test
    fun stoppingCastingPausesTheSpeakerAndTakesItsQueueToThePhoneWithoutPlayingOrUngrouping() {
        val (casting, fake) =
            castFixture(
                MaPlayer("speaker", groupMembers = listOf("speaker", "member")),
                MaPlayer("member", syncedTo = "speaker"),
            )
        casting.playSong(1, "s1")
        await { handle.isPlaying }
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { casting.target.value == PlaybackTarget.Speaker("speaker") && !handle.playWhenReady }
        casting.playSong(1, "s2")
        await {
            casting.state.value.item
                ?.id == "s2"
        }
        runBlocking { withContext(dispatcher) { fake.commands.clear() } }

        casting.stopCasting()
        await { casting.target.value == PlaybackTarget.Phone && handle.currentItem?.id == "s2" }
        assertFalse(handle.playWhenReady)
        assertEquals(listOf("player_queues/pause speaker"), speakerCommands(fake))
        assertEquals(
            listOf("speaker", "member"),
            casting.castSession
                ?.playerSnapshot
                ?.value
                ?.get("speaker")
                ?.groupMembers,
        )
        runBlocking {
            assertEquals(
                "s2",
                queues
                    .snapshot()
                    .entries
                    .single()
                    .entry.refId,
            )
            assertNull(prefs.musicAssistantSpeaker().first())
        }
    }

    private fun castThenSwitchToTv(
        casting: PlaybackController,
        fake: FakeMusicAssistantApi,
    ) {
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { casting.castSession?.queue?.value != null }
        casting.playSong(1, "s2")
        await {
            casting.state.value.item
                ?.id == "s2"
        }
        runBlocking {
            withContext(dispatcher) {
                fake.switchToInput("speaker", "xdynamic-Source1", MaCurrentMedia(null, "TV", null, null, null, null, null))
                fake.commands.clear()
            }
        }
        await {
            casting.castSession
                ?.playerSnapshot
                ?.value
                ?.get("speaker")
                ?.onOtherSource == true
        }
    }

    private fun speakerCommands(fake: FakeMusicAssistantApi) =
        runBlocking {
            withContext(dispatcher) {
                fake.commands.filter { it.startsWith("player_queues/pause") || it.startsWith("players/cmd/") }
            }
        }

    @Test
    fun handingBackFromASpeakerOnItsTvInputTakesTheQueueWithoutTouchingTheSpeakers() {
        val (casting, fake) =
            castFixture(
                MaPlayer("speaker", groupMembers = listOf("speaker", "member")),
                MaPlayer("member", syncedTo = "speaker"),
            )
        castThenSwitchToTv(casting, fake)

        casting.selectPlaybackTarget(PlaybackTarget.Phone)
        await { casting.target.value == PlaybackTarget.Phone && handle.isPlaying }
        assertEquals("s2", handle.currentItem?.id)
        assertEquals(emptyList<String>(), messages.toList())
        assertEquals(emptyList<String>(), speakerCommands(fake))
        assertEquals(
            listOf("speaker", "member"),
            casting.castSession
                ?.playerSnapshot
                ?.value
                ?.get("speaker")
                ?.groupMembers,
        )
    }

    @Test
    fun stoppingCastingFromASpeakerOnItsTvInputLeavesTheSpeakerAloneAndTakesItsQueuePaused() {
        val (casting, fake) = castFixture()
        castThenSwitchToTv(casting, fake)

        casting.stopCasting()
        await { casting.target.value == PlaybackTarget.Phone && handle.currentItem?.id == "s2" }
        assertFalse(handle.playWhenReady)
        assertEquals(emptyList<String>(), messages.toList())
        assertEquals(emptyList<String>(), speakerCommands(fake))
        runBlocking { assertNull(prefs.musicAssistantSpeaker().first()) }
    }

    @Test
    fun unreachableSpeakerOffersExplicitPhoneFallbackWithoutStartingIt() {
        val (casting, _) = castFixture()
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("speaker"))
        await { casting.castSession?.queue?.value != null }
        networkAvailable.value = false
        await { casting.castSession?.connection?.value == com.subtracks.data.musicassistant.CastConnectionState.Unreachable }

        casting.playSong(1, "s3")
        await { castUiMessages.isNotEmpty() }
        val message = castUiMessages.single()
        assertEquals(R.string.cast_play_on_phone, message.actionLabel)
        assertEquals(PlaybackTarget.Speaker("speaker"), casting.target.value)
        assertEquals(0, handle.itemCount)

        message.onAction!!.invoke()
        await {
            casting.state.value.item
                ?.id == "s3" && handle.isPlaying
        }
        assertEquals(PlaybackTarget.Phone, casting.target.value)
    }

    @Test
    fun speakerTransportUsesTheLatestGroupLeaderAndRedrawsFromEvents() {
        seedAlbum(20, sourceId = 1)
        val fake =
            FakeMusicAssistantApi(
                listOf(MaPlayer("member"), MaPlayer("leader")),
                validToken = "fake-token",
            )
        runBlocking {
            fake.connect("wss://example.test/ws", "fake-token")
            fake.playMedia("leader", listOf("opensubsonic://track/first", "opensubsonic://track/second"), MaQueueOption.Replace, null, null)
            fake.disconnect()
            fake.commands.clear()
            prefs.setMusicAssistantEnabled(true)
            prefs.setMusicAssistantAccount("wss://example.test/ws", 1, null, "fake-token")
        }
        val casting = castController(fake)
        await {
            casting.castEnabled.value && casting.castSession
                ?.players
                ?.value
                ?.size == 2
        }
        casting.selectPlaybackTarget(PlaybackTarget.Speaker("member"))
        await {
            casting.castSession
                ?.queue
                ?.value
                ?.queueId == "member"
        }
        runBlocking { withContext(dispatcher) { fake.updatePlayer("member") { it.copy(syncedTo = "leader") } } }
        await {
            casting.state.value.item
                ?.id == "first"
        }

        casting.togglePlayPause()
        runBlocking { withContext(dispatcher) {} }
        assertTrue("Expected the leader queue to receive play_pause", "player_queues/play_pause leader" in fake.commands)
        await { !casting.state.value.isPlaying }
        casting.next()
        await {
            casting.state.value.item
                ?.id == "second"
        }
        val secondId =
            casting.castSession!!
                .queue.value!!
                .currentItem!!
                .queueItemId
        casting.previous()
        await {
            casting.state.value.item
                ?.id == "first"
        }
        casting.playCastItem(secondId)
        await {
            casting.state.value.item
                ?.id == "second" && casting.state.value.isPlaying
        }

        casting.seekTo(17_999)
        await { casting.positionMs.value in 17_000..17_999 }
        casting.toggleShuffle()
        await { casting.state.value.shuffle }

        for (mode in listOf(RepeatMode.All, RepeatMode.One, RepeatMode.Off)) {
            casting.cycleRepeat()
            await { casting.state.value.repeat == mode }
        }

        assertEquals(
            listOf(
                "player_queues/play_pause leader",
                "player_queues/next leader",
                "player_queues/previous leader",
                "player_queues/play_index leader $secondId",
                "player_queues/seek leader 17",
                "player_queues/shuffle leader true",
                "player_queues/repeat leader all",
                "player_queues/repeat leader one",
                "player_queues/repeat leader off",
            ),
            fake.commands.filter { it.startsWith("player_queues/") && !it.startsWith("player_queues/get ") },
        )
        assertEquals(0, handle.itemCount)

        runBlocking {
            withContext(dispatcher) {
                fake.failNext +=
                    com.subtracks.data.musicassistant.MusicAssistantException.Command(
                        "player_queues/shuffle",
                        1,
                        "Rejected",
                    )
            }
        }
        casting.toggleShuffle()
        await { messages.isNotEmpty() }
        assertEquals(listOf(resources.getString(R.string.cast_transport_failed)), messages)
        assertTrue(casting.state.value.shuffle)
    }

    @Test
    fun restoresNonEmptySpeakerQueueAndUsesItsTrackAndPosition() {
        seedAlbum(20, sourceId = 1)
        val fake = FakeMusicAssistantApi(listOf(MaPlayer("speaker", "Desk")), validToken = "fake-token")
        runBlocking {
            fake.connect("wss://example.test/ws", "fake-token")
            fake.playMedia("speaker", listOf("opensubsonic://track/remote-track"), MaQueueOption.Replace, null, null)
            fake.disconnect()
            prefs.setMusicAssistantEnabled(true)
            prefs.setMusicAssistantAccount("wss://example.test/ws", 1, null, "fake-token")
            prefs.setMusicAssistantSpeaker("speaker")
        }

        val casting = castController(fake)
        await {
            casting.state.value.item
                ?.id == "remote-track"
        }
        await { casting.positionMs.value > 0 }
        assertEquals(PlaybackTarget.Speaker("speaker"), casting.target.value)
        assertEquals("Desk", casting.state.value.speakerName)
        assertTrue(casting.state.value.isPlaying)
        assertEquals(0, handle.itemCount)
    }

    @Test
    fun collectionSourceTitlesUseTheCollectionRatherThanTheCurrentAlbum() {
        runBlocking {
            for ((kind, title) in listOf(
                QueueKind.Library to "Songs",
                QueueKind.Starred to "Favorites",
                QueueKind.Downloaded to "Downloads",
            )) {
                assertEquals(title, controller.sourceTitle(QueueContext(kind, 1, ""), resources))
                queues.replace(emptyList(), sourceLabel = QueueCollection.forKind(kind)!!.storedLabel)
                assertEquals(title, controller.sourceTitle(QueueContext(QueueKind.Album, 1, "missing"), resources))
                assertEquals(title, controller.sourceTitle(null, resources))
                queues.replace(emptyList())
            }
        }
    }

    @Test
    fun nowPlayingNamesTheTypeOfSourceFromItsStoredLabelWhileTheQueueKeepsTheName() {
        seedAlbum(20, sourceId = 1)
        runBlocking {
            db.libraryDao().upsertSongs(
                listOf(Song(1, "lt1", "al-lt", "ar1", "Mississippi", "Love and Theft", "Bob Dylan", 100, 1, 1, null)),
            )
        }
        controller.playSong(1, "lt1")
        await {
            controller.state.value.item
                ?.id == "lt1"
        }
        val label = runBlocking { queues.sourceLabel() }!!
        assertEquals(QueueKind.Song to "Love and Theft", NamedQueueSource.parse(label))
        assertEquals("Album", runBlocking { controller.nowPlayingSource(controller.state.value.context, resources) })
        assertEquals("Love and Theft", runBlocking { controller.sourceTitle(controller.state.value.context, resources) })
        assertEquals(
            "Similar to Love and Theft",
            runBlocking { controller.nowPlayingSource(controller.state.value.context, resources, generated = true) },
        )
        // After process death only the stored cursor is left: the kind comes from it, not from the current entry,
        // and a playlist or artist is named.
        runBlocking { queues.replace(emptyList(), sourceLabel = NamedQueueSource.label(QueueKind.Playlist, "Jazz tunes")) }
        assertEquals("Jazz tunes", runBlocking { controller.nowPlayingSource(QueueContext(QueueKind.Song, 1, "s1"), resources) })
        runBlocking { queues.replace(emptyList(), sourceLabel = NamedQueueSource.label(QueueKind.Artist, "Bob Dylan")) }
        assertEquals("Bob Dylan", runBlocking { controller.nowPlayingSource(QueueContext(QueueKind.Song, 1, "s1"), resources) })
    }

    @Test
    fun autoplaySongsAfterAFiniteSourceAreLabelledSimilarToIt() {
        seedAlbum(20, sourceId = 1)
        runBlocking {
            prefs.setAutoplaySimilar(true)
            queues.replace(listOf(queues.songEntry(1, "s1"), queues.songEntry(1, "s2")), sourceLabel = "Jazz tunes")
            queues.appendExtension(queues.snapshot(), 1, listOf("s10"))
            queues.setCursor(0)
        }
        controller.connect()
        await {
            controller.ready.value && controller.state.value.item
                ?.id == "s1"
        }
        assertFalse(controller.state.value.generated)
        assertEquals(
            SourceHeading("Jazz tunes"),
            runBlocking { controller.sourceHeading(controller.state.value.context, resources, generated = false) },
        )
        controller.playAt(2)
        await {
            controller.state.value.item
                ?.id == "s10"
        }
        assertTrue(controller.state.value.generated)
        assertEquals(
            SourceHeading("Similar to Jazz tunes", similar = true),
            runBlocking { controller.sourceHeading(controller.state.value.context, resources, generated = true) },
        )
    }

    @Test
    fun endlessMixesKeepTheirNameWhenAutoplayExtendsThem() {
        runBlocking {
            queues.replace(emptyList(), sourceLabel = QueueCollection.SmartShuffle.storedLabel)
            assertEquals(SourceHeading("Smart Shuffle"), controller.sourceHeading(null, resources, generated = true))
            queues.replace(emptyList(), sourceLabel = QueueCollection.InstantMix.storedLabel)
            assertEquals(SourceHeading("Instant Mix"), controller.sourceHeading(null, resources, generated = true))
            queues.replace(emptyList(), sourceLabel = QueueCollection.QueueBuilder.storedLabel)
            assertEquals(SourceHeading("Queue Builder"), controller.sourceHeading(null, resources, generated = true))
            queues.replace(emptyList(), sourceLabel = QueueCollection.Favorites.storedLabel)
            assertEquals(SourceHeading("Similar to Favorites", similar = true), controller.sourceHeading(null, resources, generated = true))
            queues.replace(emptyList())
            assertNull(controller.sourceHeading(QueueContext(QueueKind.Song, 1, "s10"), resources, generated = true))
        }
    }

    @Test
    fun aQueueBuilderQueueRefillsFromItsOwnPicksAndKeepsThemWithAutoplayOff() {
        networkAvailable.value = true
        seedAlbum(20, sourceId = 1)
        var similarCalls = 0
        autoplayGenerate = {
            similarCalls++
            listOf("s12")
        }
        builtRefill = { listOf("s10", "s11") }
        controller.playMix(1, listOf("s1", "s2"), QueueCollection.QueueBuilder)
        await { runBlocking { queues.snapshot().size } == 4L }
        assertTrue(builtRefillExclusions.first().containsAll(listOf("s1", "s2")))
        assertEquals(0, similarCalls)

        // Switching autoplay off trims only autoplay's own songs, never a Queue Builder refill.
        controller.setAutoplaySimilar(false)
        controller.playAt(1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        assertEquals(4L, runBlocking { queues.snapshot().size })
        assertNotNull(runBlocking { queues.extensionStart() })
    }

    @Test
    fun whenTheQueueBuilderPicksRunOutSimilarSongsTakeOverOnlyWithAutoplayOn() {
        networkAvailable.value = true
        seedAlbum(20, sourceId = 1)
        var similarCalls = 0
        autoplayGenerate = {
            similarCalls++
            listOf("s12")
        }
        controller.playMix(1, listOf("s1", "s2"), QueueCollection.QueueBuilder)
        await { builtRefillExclusions.isNotEmpty() }
        Thread.sleep(200)
        assertEquals(0, similarCalls)
        assertEquals(2L, runBlocking { queues.snapshot().size })

        runBlocking { prefs.setAutoplaySimilar(true) }
        await { runBlocking { queues.snapshot().size } == 3L }
        assertTrue(similarCalls > 0)
    }

    @Test
    fun restoredWrappedRadioRefillsFromPeriodSeedsWithAutoplayOff() {
        seedAlbum(20, sourceId = 1)
        autoplayGenerate = { listOf("s1", "s12") }
        runBlocking {
            queues.replace(
                listOf(queues.songEntry(1, "s1"), queues.songEntry(1, "s2")),
                sourceLabel = QueueCollection.wrappedRadioLabel(listOf("missing", "s3")),
            )
            queues.setCursor(0)
        }

        controller.connect()
        await { controller.ready.value }
        controller.playAt(1)

        await { runBlocking { queues.snapshot().size } == 3L }
        assertTrue(autoplaySeeds.isNotEmpty())
        assertTrue(autoplaySeeds.all { it == ("s3" to false) })
        assertEquals(
            "s12",
            runBlocking { queues.itemAt(queues.snapshot(), 2)?.song?.id },
        )
        assertEquals(
            SourceHeading("Wrapped Radio"),
            runBlocking { controller.sourceHeading(controller.state.value.context, resources, generated = true) },
        )
    }

    @Test
    fun aRestoredQueueBuilderQueueKeepsItsRefillWithAutoplayOff() {
        seedAlbum(20, sourceId = 1)
        runBlocking {
            queues.replace(
                listOf(queues.songEntry(1, "s1"), queues.songEntry(1, "s2")),
                sourceLabel = QueueCollection.QueueBuilder.storedLabel,
            )
            queues.appendExtension(queues.snapshot(), 1, listOf("s10", "s11"))
            queues.setCursor(0)
        }
        controller.connect()
        await {
            controller.ready.value && controller.state.value.item
                ?.id == "s1"
        }
        controller.playAt(1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        assertEquals(4L, runBlocking { queues.snapshot().size })
        assertNotNull(runBlocking { queues.extensionStart() })
    }

    @Test
    fun aSongPathEndsAtItsDestinationEvenWithAutoplayOn() {
        networkAvailable.value = true
        seedAlbum(20, sourceId = 1)
        var similarCalls = 0
        autoplayGenerate = {
            similarCalls++
            listOf("s10")
        }
        builtRefill = { listOf("s11") }
        runBlocking { prefs.setAutoplaySimilar(true) }
        controller.playMix(1, listOf("s1", "s2"), QueueCollection.SongPath)
        await { controller.state.value.isPlaying }
        controller.setAutoplaySimilar(true)
        Thread.sleep(300)
        assertEquals(2L, runBlocking { queues.snapshot().size })
        assertEquals(0, similarCalls)
        assertTrue(builtRefillExclusions.isEmpty())
        assertEquals(SourceHeading("Song Path"), runBlocking { controller.sourceHeading(null, resources, generated = false) })
    }

    @Test
    fun aRestoredSongPathStaysFinite() {
        networkAvailable.value = true
        seedAlbum(20, sourceId = 1)
        var similarCalls = 0
        autoplayGenerate = {
            similarCalls++
            listOf("s10")
        }
        runBlocking {
            prefs.setAutoplaySimilar(true)
            queues.replace(
                listOf(queues.songEntry(1, "s1"), queues.songEntry(1, "s2")),
                sourceLabel = QueueCollection.SongPath.storedLabel,
            )
            queues.setCursor(0)
        }
        controller.connect()
        await {
            controller.ready.value && controller.state.value.item
                ?.id == "s1"
        }
        controller.playAt(1)
        await { controller.state.value.isPlaying }
        Thread.sleep(300)
        assertEquals(2L, runBlocking { queues.snapshot().size })
        assertEquals(0, similarCalls)
    }

    @Test
    fun anArtistRadioIsNamedAfterTheArtistAndKeepsItsNameWhenExtended() {
        seedAlbum(20, sourceId = 1)
        controller.playMix(1, listOf("s1", "s2"), QueueCollection.ArtistRadio, QueueCollection.artistRadioLabel("Bob Dylan"))
        await { controller.state.value.isPlaying }
        assertEquals(SourceHeading("Bob Dylan radio"), runBlocking { controller.sourceHeading(null, resources, generated = false) })
        assertEquals(SourceHeading("Bob Dylan radio"), runBlocking { controller.sourceHeading(null, resources, generated = true) })
    }

    @Test
    fun persistedAutoplayPreferenceDrivesRefillAndTruncation() {
        networkAvailable.value = true
        seedAlbum(20, sourceId = 1)
        autoplayGenerate = { listOf("s10") }
        controller.playMix(1, listOf("s1", "s2"), QueueCollection.InstantMix)
        await { controller.state.value.isPlaying }
        runBlocking { prefs.setAutoplaySimilar(true) }
        await { runBlocking { queues.snapshot().size } == 3L }
        runBlocking { prefs.setAutoplaySimilar(false) }
        await { runBlocking { queues.snapshot().size } == 2L }
        assertNull(runBlocking { queues.extensionStart() })
    }

    @Test
    fun disabledAutoplayRestorationKeepsCurrentSongTimeAndDropsUnplayedTail() {
        seedAlbum(20, sourceId = 1)
        runBlocking {
            queues.replace(listOf(queues.songEntry(1, "s1"), queues.songEntry(1, "s2")))
            queues.appendExtension(queues.snapshot(), 1, listOf("s10", "s11"))
            queues.setCursor(0)
            queues.setPosition(2345, "s1")
        }
        controller.connect()
        await {
            controller.ready.value && controller.state.value.item
                ?.id == "s1" && runBlocking { queues.extensionStart() } == null
        }
        assertEquals(2L, runBlocking { queues.snapshot().size })
        assertEquals(2345L, handle.currentPositionMs)
    }

    @Test
    fun autoplayAppendsWithoutRestartingAndDisableTrimsOnlyTheTail() {
        networkAvailable.value = true
        seedAlbum(20, sourceId = 1)
        autoplayGenerate = { listOf("s10", "s11", "s12") }
        controller.playMix(1, listOf("s1", "s2"), QueueCollection.InstantMix)
        await { controller.state.value.isPlaying }
        handle.positionMs = 1234
        controller.setAutoplaySimilar(true)
        await { runBlocking { queues.snapshot().size } == 5L }
        await { handle.items.any { it.id == "s10" } }
        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(1234L, handle.currentPositionMs)
        controller.setAutoplaySimilar(false)
        await { runBlocking { queues.extensionStart() } == null && handle.items.size == 2 }
        assertEquals(listOf("s1", "s2"), handle.items.map { it.id })
        assertEquals(1234L, handle.currentPositionMs)
    }

    @Test
    fun enteringShuffleOrRepeatTrimsTheGeneratedTail() {
        networkAvailable.value = true
        seedAlbum(20, sourceId = 1)
        autoplayGenerate = { listOf("s10", "s11") }
        controller.playMix(1, listOf("s1", "s2"), QueueCollection.InstantMix)
        await { controller.state.value.isPlaying }
        controller.setAutoplaySimilar(true)
        await { runBlocking { queues.snapshot().size } == 4L }
        controller.toggleShuffle()
        await { controller.state.value.shuffle && runBlocking { queues.extensionStart() } == null }
        assertEquals(2L, runBlocking { queues.snapshot().size })
        controller.toggleShuffle()
        await { !controller.state.value.shuffle }
        controller.playAt(1)
        await { runBlocking { queues.snapshot().size } == 4L }
        controller.cycleRepeat()
        await { controller.state.value.repeat != RepeatMode.Off && runBlocking { queues.extensionStart() } == null }
        assertEquals(2L, runBlocking { queues.snapshot().size })
    }

    @Test
    fun aCancelledAutoplayResultCannotChangeTheReplacementQueue() {
        networkAvailable.value = true
        seedAlbum(20, sourceId = 1)
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        autoplayGenerate = {
            started.complete(Unit)
            release.await()
            listOf("s10")
        }
        controller.playMix(1, listOf("s1", "s2"), QueueCollection.InstantMix)
        await { controller.state.value.isPlaying }
        controller.setAutoplaySimilar(true)
        runBlocking { withTimeout(TEST_TIMEOUT_MS) { started.await() } }
        controller.setAutoplaySimilar(false)
        controller.playMix(1, listOf("s3"), QueueCollection.InstantMix)
        await {
            controller.state.value.item
                ?.id == "s3"
        }
        release.complete(Unit)
        runBlocking { withContext(dispatcher) { } }
        assertEquals(1L, runBlocking { queues.snapshot().size })
        assertEquals(listOf("s3"), handle.items.map { it.id })
    }

    @Test
    fun losingNetworkCancelsAnOnlineAutoplayRequest() {
        networkAvailable.value = true
        seedAlbum(20, sourceId = 1)
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val cancelled = kotlinx.coroutines.CompletableDeferred<Unit>()
        autoplayGenerate = {
            started.complete(Unit)
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        controller.playMix(1, listOf("s1", "s2"), QueueCollection.InstantMix)
        await { controller.state.value.isPlaying }
        controller.setAutoplaySimilar(true)
        runBlocking { withTimeout(TEST_TIMEOUT_MS) { started.await() } }
        networkAvailable.value = false
        runBlocking { withTimeout(TEST_TIMEOUT_MS) { cancelled.await() } }
        controller.setAutoplaySimilar(false)
        assertEquals(2L, runBlocking { queues.snapshot().size })
    }

    @Test
    fun aMixPlaysInItsOwnOrderWithShuffleOffUnderItsCollectionTitle() {
        seedAlbum(3, sourceId = 1)

        controller.playMix(1, listOf("s3", "s1"), QueueCollection.SmartShuffle)
        awaitUntil("mix starts") {
            controller.state.value.item
                ?.id == "s3"
        }

        assertEquals(listOf("s3", "s1"), handle.items.map { it.id })
        assertFalse(controller.state.value.shuffle)
        assertEquals("Smart Shuffle", runBlocking { controller.sourceTitle(controller.state.value.context, resources) })
    }

    @Test
    fun libraryPlayAndShuffleUseTheEntireFilteredResultAcrossPages() {
        seedAlbum(180, sourceId = 1)
        runBlocking { db.libraryDao().setSongStar(1, "s180", 1) }
        val spec = SongListSpec(sort = SongSort.Album, descending = true, starred = StarredFilter.NotStarred, search = "Song 1")
        val expected = (1..179).reversed().filter { "Song $it".startsWith("Song 1") }.map { "s$it" }
        assertTrue(expected.size > 60)

        controller.shuffleAlbum(1, "al1")
        awaitUntil("initial shuffle is active") { controller.state.value.shuffle }

        controller.playLibrarySongs(1, spec, 0, disableShuffle = true)
        awaitUntil("filtered songs start in order") {
            controller.state.value.item
                ?.id == expected.first() && controller.state.value.context
                ?.kind == QueueKind.Library
        }
        assertFalse(controller.state.value.shuffle)
        val ordered = runBlocking { queues.snapshot() }
        assertEquals(
            queues.libraryEntry(1, spec).refId,
            ordered.entries
                .single()
                .entry.refId,
        )
        assertEquals(expected.size.toLong(), ordered.contextSize)
        assertTrue(handle.items.size < expected.size)

        controller.playAt(expected.lastIndex.toLong())
        awaitUntil("the last result plays past the first page") {
            controller.state.value.item
                ?.id == expected.last()
        }

        controller.shuffleLibrarySongs(1, spec)
        awaitUntil("the result is shuffled") { controller.state.value.shuffle }
        runBlocking {
            val shuffled = queues.snapshot()
            val ids = (0L until shuffled.size).map { queues.itemAt(shuffled, it)?.song?.id }
            assertEquals(expected.toSet(), ids.toSet())
            assertEquals(expected.size, ids.size)
        }
    }

    @Test
    fun libraryPlaybackOfflineIntersectsDownloadsWithSearchAndFavorites() {
        seedAlbum(15, sourceId = 1)
        runBlocking {
            for (id in listOf("s1", "s2", "s12", "s14")) db.libraryDao().setSongStar(1, id, 1)
        }
        for (id in listOf("s1", "s2", "s12", "s13")) markDownloaded(1, id)
        setOffline()
        val spec =
            SongListSpec(sort = SongSort.Album, descending = true, starred = StarredFilter.Starred, downloaded = true, search = "Song 1")

        controller.playLibrarySongs(1, spec, 0, disableShuffle = true)
        awaitUntil("offline result plays in order") {
            controller.state.value.item
                ?.id == "s12"
        }
        assertEquals(listOf("s12", "s1"), handle.items.map { it.id })
        assertEquals(2L, runBlocking { queues.snapshot().contextSize })

        controller.shuffleLibrarySongs(1, spec)
        awaitUntil("offline result shuffles") { controller.state.value.shuffle }
        assertEquals(setOf("s12", "s1"), handle.items.map { it.id }.toSet())
    }

    @Test
    fun favoriteSongPlaybackFollowsTheSortAndKeepsOnlyDownloadedFavoritesOffline() {
        seedAlbum(5, sourceId = 1)
        runBlocking {
            db.libraryDao().setSongStar(1, "s2", 100)
            db.libraryDao().setSongStar(1, "s4", 300)
            db.libraryDao().setSongStar(1, "s5", 500)
        }
        for (id in listOf("s1", "s2", "s4")) markDownloaded(1, id)
        setOffline()
        val spec = SongListSpec(sort = SongSort.Starred, starred = StarredFilter.Starred, downloaded = true)

        controller.playFavoriteSongs(1, spec, 0, shuffled = false, inOrder = true)
        awaitUntil("sorted favorites play offline") { controller.state.value.item != null }
        assertEquals(listOf("s4", "s2"), handle.items.map { it.id })
        assertEquals("Favorites", runBlocking { controller.sourceTitle(controller.state.value.context, resources) })

        controller.playFavoriteSongs(1, spec, 0, shuffled = true, inOrder = false)
        awaitUntil("favorites shuffle") { controller.state.value.shuffle }
        assertEquals(setOf("s2", "s4"), handle.items.map { it.id }.toSet())
        assertEquals(2L, runBlocking { queues.snapshot().contextSize })
    }

    @Test
    fun libraryPlaybackPersistsItsCollectionLabelThroughUndo() {
        seedAlbum(3, sourceId = 1)
        controller.playLibrarySongs(1, SongListSpec(), 0)
        awaitUntil("songs start") { controller.state.value.item != null }
        assertNotNull(runBlocking { queues.sourceLabel() })
        runBlocking {
            assertTrue(controller.clearUpcoming())
            controller.undo()
        }
        assertEquals("Songs", runBlocking { controller.sourceTitle(null, resources) })
    }

    @Test
    fun queueSourceLabelIsCapturedAndSurvivesClearAndUndo() {
        seedAlbum(3, sourceId = 1)
        runBlocking {
            db.libraryDao().upsertAlbums(
                listOf(
                    Album(
                        sourceId = 1,
                        id = "al1",
                        artistId = "ar1",
                        name = "Album",
                        albumArtist = "Artist",
                        created = 0,
                        coverArt = null,
                        genre = null,
                        year = null,
                        starred = null,
                        songCount = 3,
                    ),
                ),
            )
        }
        controller.playAlbum(1, "al1", 0)
        awaitUntil("album starts") {
            controller.state.value.item
                ?.id == "s1"
        }
        val stored = NamedQueueSource.label(QueueKind.Album, "Album")
        assertEquals(stored, runBlocking { queues.sourceLabel() })
        runBlocking {
            controller.clearUpcoming()
            controller.undo()
        }
        assertEquals(stored, runBlocking { queues.sourceLabel() })
        assertEquals("Album", runBlocking { controller.sourceTitle(null, resources) })
    }

    @Test
    fun playbackStateTracksTheActualEncodingIncludingUnknownValues() {
        seedAlbum(2, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.item != null }
        assertNull(controller.state.value.audioEncoding)

        val original =
            com.subtracks.data.model
                .AudioEncoding("audio/flac", sampleRate = 96000, channels = 2)
        handle.audioEncoding = original
        handle.playbackOrigin = PlaybackOrigin.Downloaded
        handle.emitEvents()
        await { controller.state.value.audioEncoding == original && controller.state.value.playbackOrigin == PlaybackOrigin.Downloaded }

        val transcoded =
            com.subtracks.data.model
                .AudioEncoding("audio/mpeg", bitrate = 192000, sampleRate = 44100, channels = 2)
        handle.audioEncoding = transcoded
        handle.playbackOrigin = PlaybackOrigin.Transcoding
        handle.emitEvents()
        await { controller.state.value.audioEncoding == transcoded && controller.state.value.playbackOrigin == PlaybackOrigin.Transcoding }
        assertEquals(
            "MP3",
            controller.state.value.audioEncoding
                ?.format,
        )

        handle.audioEncoding = null
        handle.emitEvents()
        await { controller.state.value.audioEncoding == null }

        handle.audioEncoding = original
        handle.playbackOrigin = PlaybackOrigin.Downloaded
        handle.emitEvents()
        await { controller.state.value.audioEncoding == original && controller.state.value.playbackOrigin == PlaybackOrigin.Downloaded }
        handle.clear()
        await {
            controller.state.value.item == null && controller.state.value.audioEncoding == null &&
                controller.state.value.playbackOrigin == null
        }
    }

    @Test
    fun networkRecoveryRetriesTheSameTrackAtItsSavedPositionOnlyOnce() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }
        // Nothing is downloaded, so the failed song waits for the network instead of moving on.
        networkAvailable.value = false
        runBlocking { withContext(dispatcher) { } }
        handle.positionMs = 12345
        handle.fail(UiMessage(R.string.playback_error_network))
        runBlocking { withContext(dispatcher) { } }
        assertEquals("s1", handle.currentItem?.id)
        handle.operations.clear()
        networkAvailable.value = true
        await { handle.operations.contains("prepare") }
        runBlocking { withContext(dispatcher) { } }
        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(12345L, handle.currentPositionMs)
        assertTrue(handle.playWhenReady)
        val prepares = handle.operations.count { it == "prepare" }
        networkAvailable.value = false
        runBlocking { withContext(dispatcher) { } }
        networkAvailable.value = true
        runBlocking { withContext(dispatcher) { controller.retryNetworkPlayback() } }
        assertEquals(prepares, handle.operations.count { it == "prepare" })
    }

    @Test
    fun networkRecoveryRespectsPauseWhileWaitingForConnectivity() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }
        handle.fail(UiMessage(R.string.playback_error_network))
        controller.togglePlayPause()
        await { !handle.playWhenReady }
        handle.operations.clear()
        networkAvailable.value = true
        runBlocking { withContext(dispatcher) { controller.retryNetworkPlayback() } }
        assertFalse(handle.operations.contains("prepare"))
        assertFalse(handle.playWhenReady)
    }

    @Test
    fun networkRecoveryDoesNotOverwriteAnExplicitSeek() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }
        handle.positionMs = 12345
        handle.fail(UiMessage(R.string.playback_error_network))
        controller.seekTo(45000)
        handle.operations.clear()
        networkAvailable.value = true
        runBlocking { withContext(dispatcher) { controller.retryNetworkPlayback() } }
        assertFalse(handle.operations.contains("prepare"))
        await { runBlocking { queues.cursorPositionMs() } == 45000L }
    }

    @Test
    fun networkRecoveryDoesNotRestartATrackAfterTheUserSkips() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }
        handle.fail(UiMessage(R.string.playback_error_network))
        controller.next()
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        handle.operations.clear()
        networkAvailable.value = true
        runBlocking { withContext(dispatcher) { controller.retryNetworkPlayback() } }
        assertFalse(handle.operations.contains("prepare"))
        assertEquals(
            "s2",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun networkRecoveryIgnoresServerRefusalsAndOfflineMode() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }
        handle.fail(UiMessage(R.string.playback_error_refused))
        handle.operations.clear()
        networkAvailable.value = true
        runBlocking { withContext(dispatcher) { controller.retryNetworkPlayback() } }
        assertFalse(handle.operations.contains("prepare"))

        networkAvailable.value = false
        runBlocking { withContext(dispatcher) { } }
        handle.fail(UiMessage(R.string.playback_error_network))
        sources.setOfflineMode(true)
        await { sources.offline.value && controller.state.value.item == null }
        handle.operations.clear()
        networkAvailable.value = true
        runBlocking { withContext(dispatcher) { controller.retryNetworkPlayback() } }
        assertFalse(handle.operations.contains("prepare"))
        assertFalse(handle.playWhenReady)
    }

    @Test
    fun withNoNetworkAPartlyDownloadedQueuePlaysOnlyItsDownloadedSongsWithoutTurningOnOfflineMode() {
        networkAvailable.value = false
        seedAlbum(5, sourceId = 1)
        markDownloaded(1, "s2")
        markDownloaded(1, "s4")
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }
        assertEquals(listOf("s2", "s4"), handle.items.map { it.id })
        assertEquals(
            "s2",
            controller.state.value.item
                ?.id,
        )
        assertFalse(sources.offline.value)
    }

    @Test
    fun losingTheNetworkLetsTheStreamingSongFinishWithOnlyDownloadedSongsAfterItUntilTheNetworkIsBack() {
        seedAlbum(5, sourceId = 1)
        markDownloaded(1, "s3")
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying && handle.itemCount == 5 }
        handle.operations.clear()

        networkAvailable.value = false
        await { handle.itemCount == 2 }
        assertEquals(listOf("s1", "s3"), handle.items.map { it.id })
        assertEquals("s1", handle.currentItem?.id)
        assertFalse("the buffered song must not restart", handle.operations.contains("prepare"))

        // It ends: the next song is the downloaded one.
        handle.advanceTo(1)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        networkAvailable.value = true
        await { handle.itemCount == 5 }
        assertEquals("s3", handle.currentItem?.id)
        assertFalse(sources.offline.value)
    }

    @Test
    fun aStreamThatFailsWithNoNetworkMovesOnToTheNextDownloadedSong() {
        seedAlbum(5, sourceId = 1)
        markDownloaded(1, "s4")
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying && handle.itemCount == 5 }

        networkAvailable.value = false
        await { handle.itemCount == 2 }
        handle.fail(UiMessage(R.string.playback_error_network))
        await {
            controller.state.value.item
                ?.id == "s4"
        }
        assertTrue(handle.playWhenReady)
        assertEquals(listOf("s4"), handle.items.map { it.id })
    }

    @Test
    fun aStreamThatFailedBeforeTheNetworkWentAwayMovesOnToTheNextDownloadedSong() {
        seedAlbum(5, sourceId = 1)
        markDownloaded(1, "s3")
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying && handle.itemCount == 5 }
        handle.fail(UiMessage(R.string.playback_error_network))
        networkAvailable.value = false
        await {
            controller.state.value.item
                ?.id == "s3"
        }
        assertTrue(handle.playWhenReady)
    }

    @Test
    fun aSessionAlbumUsesThePhoneQueueAndPublishesOneBoundedWindowWithoutPlaying() {
        seedAlbum(60, 1)
        runBlocking(dispatcher) {
            controller.sessionAlbum(1, "al1", 30) { window ->
                assertTrue(handle.items.isEmpty())
                assertTrue(window.items.all { it.albumContext })
                handle.setWindow(window.items, window.startIndex, window.startPositionMs)
            }
            assertEquals(30L, queues.cursor())
            assertEquals(60L, queues.snapshot().size)
            assertEquals(
                "s31",
                controller.state.value.item
                    ?.id,
            )
            assertEquals(listOf("setWindow(size=51, start=25, position=0)"), handle.operations.filter { it.startsWith("setWindow") })
            assertFalse(handle.operations.contains("play"))
            assertFalse(handle.operations.contains("prepare"))
            assertTrue(controller.ready.value)
            assertTrue(runCatching { controller.sessionAlbum(2, "al1", 0) { error("stale source") } }.isFailure)
            assertEquals(30L, queues.cursor())
            assertEquals(
                1L,
                queues
                    .snapshot()
                    .entries
                    .single()
                    .entry.sourceId,
            )
        }
    }

    @Test
    fun aColdSessionResumePublishesTheSavedOffsetOnceAndPhoneConnectDoesNotLoadAgain() {
        seedAlbum(3, 1)
        runBlocking(dispatcher) {
            queues.replace(listOf(queues.albumEntry(1, "al1")))
            queues.setCursor(1)
            queues.setPosition(12_345L, "s2")
            controller.sessionResume { window ->
                assertTrue(handle.items.isEmpty())
                handle.setWindow(window.items, window.startIndex, window.startPositionMs)
            }
            controller.connect()
            assertEquals(
                "s2",
                controller.state.value.item
                    ?.id,
            )
            assertEquals(12_345L, controller.positionMs.value)
            assertEquals(12_345L, queues.cursorPositionMs())
            assertEquals(1, handle.operations.count { it.startsWith("setWindow") })
            assertFalse(handle.playWhenReady)
        }
    }

    @Test
    fun playingAnAlbumLoadsAWindowAroundTheStart() {
        seedAlbum(60, sourceId = 1)

        controller.playAlbum(1, "al1", 30)
        await { handle.operations.contains("play") }

        assertEquals(51, handle.itemCount)
        assertEquals(25, handle.currentIndex)
        assertEquals("s31", handle.currentItem?.id)
        assertEquals(listOf("prepare", "play"), handle.operations.takeLast(2))
    }

    @Test
    fun upcomingItemIsTheNextQueueItemWithItsCoverArt() {
        seedAlbum(3, sourceId = 1)
        runBlocking {
            db.libraryDao().upsertAlbums(
                listOf(
                    Album(
                        sourceId = 1,
                        id = "al1",
                        artistId = "ar1",
                        name = "Album",
                        albumArtist = "Artist",
                        created = 0,
                        coverArt = "cover-al1",
                        genre = null,
                        year = null,
                        starred = null,
                        songCount = 3,
                    ),
                ),
            )
        }
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        assertEquals("cover-al1", runBlocking { controller.upcomingItem()?.coverArtId })
    }

    @Test
    fun previousItemIsThePreviousQueueItemWithItsCoverArt() {
        seedAlbum(3, sourceId = 1)
        runBlocking {
            db.libraryDao().upsertAlbums(
                listOf(
                    Album(
                        sourceId = 1,
                        id = "al1",
                        artistId = "ar1",
                        name = "Album",
                        albumArtist = "Artist",
                        created = 0,
                        coverArt = "cover-al1",
                        genre = null,
                        year = null,
                        starred = null,
                        songCount = 3,
                    ),
                ),
            )
        }
        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        assertEquals("s1", runBlocking { controller.previousItem()?.id })
        assertEquals("cover-al1", runBlocking { controller.previousItem()?.coverArtId })
    }

    @Test
    fun previousItemIsNullAtTheStartOfTheQueue() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        assertNull(runBlocking { controller.previousItem() })
    }

    @Test
    fun previousItemWrapsToTheEndWithRepeatAll() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.cycleRepeat()
        assertEquals(RepeatMode.All, controller.state.value.repeat)

        assertEquals("s3", runBlocking { controller.previousItem()?.id })
    }

    @Test
    fun upcomingItemIsNullAtTheEndOfTheQueue() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        assertNull(runBlocking { controller.upcomingItem() })
    }

    @Test
    fun upcomingItemWrapsToTheStartWithRepeatAll() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }
        controller.cycleRepeat()
        assertEquals(RepeatMode.All, controller.state.value.repeat)

        assertEquals("s1", runBlocking { controller.upcomingItem()?.id })
    }

    @Test
    fun upcomingItemWrapsToTheStartWithRepeatOne() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }
        controller.cycleRepeat()
        controller.cycleRepeat()
        assertEquals(RepeatMode.One, controller.state.value.repeat)

        assertEquals("s1", runBlocking { controller.upcomingItem()?.id })
    }

    @Test
    fun previousTrackMovesBackEvenOncePreviousWouldRestart() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        handle.positionMs = 3_100
        controller.previousTrack()

        await {
            controller.state.value.item
                ?.id == "s1"
        }
    }

    @Test
    fun offlinePreviousItemMatchesTheTrackPreviousSkipsTo() {
        seedAlbum(5, sourceId = 1)
        markDownloaded(1, "s1")
        markDownloaded(1, "s4")
        setOffline()
        controller.playAlbum(1, "al1", 3)
        await {
            controller.state.value.item
                ?.id == "s4"
        }

        assertEquals("s1", runBlocking { controller.previousItem()?.id })
    }

    @Test
    fun offlineUpcomingItemMatchesTheTrackNextPlays() {
        seedAlbum(4, sourceId = 1)
        markDownloaded(1, "s1")
        markDownloaded(1, "s3")
        setOffline()
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        assertEquals("s3", runBlocking { controller.upcomingItem()?.id })
    }

    @Test
    fun advancingShiftsTheWindowAndKeepsItBounded() {
        seedAlbum(100, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        repeat(60) { step ->
            handle.advanceTo(handle.currentIndex + 1)
            await {
                controller.state.value.item
                    ?.id == "s${step + 2}"
            }
        }

        assertTrue(handle.itemCount <= 51)
        assertEquals(
            "s61",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun togglingPlayOnARestoredQueuePreparesBeforePlaying() {
        seedAlbum(5, sourceId = 1)
        runBlocking { queues.replace(listOf(queues.albumEntry(1, "al1"))) }

        controller.connect()
        await { handle.items.isNotEmpty() }
        handle.operations.clear()

        controller.togglePlayPause()
        await { handle.operations.contains("play") }

        assertEquals(listOf("prepare", "play"), handle.operations)
    }

    @Test
    fun resumeAfterProcessDeathPlaysTheSavedQueueFromItsSongAndPositionWithoutDuplicatingIt() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        runBlocking { queues.setPosition(12_000L) }
        val queuedBefore = runBlocking { queues.snapshot().size }

        val restoredHandle = FakePlayerHandle()
        val restored = controllerOn(dispatcher, restoredHandle)
        assertTrue(runBlocking { withTimeout(TEST_TIMEOUT_MS) { restored.resume() } })
        await { restoredHandle.playWhenReady }

        assertEquals(
            "s2",
            restored.state.value.item
                ?.id,
        )
        assertEquals(12_000L, restored.positionMs.value)
        assertEquals(queuedBefore, runBlocking { queues.snapshot().size })
        assertEquals(1L, runBlocking { queues.cursor() })
    }

    @Test
    fun resumeAfterTheServiceStoppedReconnectsAndPlaysTheSameQueue() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 1)
        await { handle.playWhenReady }
        handle.pause()
        connection.disconnect()
        await { controller.state.value.item == null }

        assertTrue(runBlocking { withTimeout(TEST_TIMEOUT_MS) { controller.resume() } })
        await { handle.playWhenReady }

        assertEquals(
            "s2",
            controller.state.value.item
                ?.id,
        )
        assertEquals(3L, runBlocking { queues.snapshot().size })
    }

    @Test
    fun aResumeBeforeTheNetworkIsUpKeepsTheSavedSongAndTheWholeQueueReturnsWithTheNetwork() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 1)
        await { handle.playWhenReady }
        handle.pause()
        connection.disconnect()
        await { controller.state.value.item == null }
        // A cold start from the widget can restore before the system reports the network to the new process.
        networkAvailable.value = false

        assertTrue(runBlocking { withTimeout(TEST_TIMEOUT_MS) { controller.resume() } })
        assertEquals(
            "s2",
            controller.state.value.item
                ?.id,
        )
        assertFalse(sources.offline.value)

        networkAvailable.value = true
        await { handle.itemCount == 3 }
        assertEquals("s2", handle.currentItem?.id)
    }

    @Test
    fun aPauseFromOutsideTheAppSavesThePositionForTheNextResume() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { handle.playWhenReady }
        handle.positionMs = 7_000L

        handle.pause()

        await { runBlocking { queues.cursorPositionMs() } == 7_000L }
    }

    @Test
    fun resumeWhilePlayingKeepsPlaying() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { handle.playWhenReady }

        assertTrue(runBlocking { withTimeout(TEST_TIMEOUT_MS) { controller.resume() } })

        assertTrue(handle.playWhenReady)
        assertFalse(handle.operations.contains("pause"))
    }

    @Test
    fun resumeWithNothingQueuedReportsNothingToResume() {
        seedAlbum(3, sourceId = 1)

        assertFalse(runBlocking { withTimeout(TEST_TIMEOUT_MS) { controller.resume() } })

        assertFalse(handle.playWhenReady)
        assertEquals(0L, runBlocking { queues.snapshot().size })
    }

    @Test
    fun theReadyStateResolvesWithTheRestoredItemAlreadyInPlace() {
        seedAlbum(5, sourceId = 1)
        runBlocking { queues.replace(listOf(queues.albumEntry(1, "al1"))) }

        assertFalse(controller.ready.value)

        controller.connect()
        await { controller.ready.value }

        assertNotNull("the mini player must be drawable once ready", controller.state.value.item)
    }

    @Test
    fun nextAdvancesTheCursor() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        assertTrue(handle.operations.contains("seekToIndex(1)"))
        assertTrue(controller.state.value.hasPrevious)
    }

    @Test
    fun aQueuedTrackPlaysNextAndIsConsumed() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        assertEquals("s3", runBlocking { controller.upcomingItem()?.id })
    }

    @Test
    fun addingToTheQueueFromAMiddleTrackPlaysTheQueuedTrackNext() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "s3"
        }
    }

    @Test
    fun playNextGoesInFrontOfTheQueuedTracks() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")
        seedSong("x2", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.playNext(1, QueueKind.Song, "x2")
        await { runBlocking { controller.upcomingItem()?.id } == "x2" }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "x2"
        }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }
    }

    @Test
    fun albumTracksAndQueuedSinglesCarryDifferentGainContexts() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await { handle.items.any { it.id == "s1" } }
        assertTrue(handle.items.first { it.id == "s1" }.albumContext)

        controller.playNext(1, QueueKind.Song, "x1")
        await { handle.items.any { it.id == "x1" } }

        assertFalse(handle.items.first { it.id == "x1" }.albumContext)
    }

    @Test
    fun queuedAlbumsCarryAlbumGain() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await { handle.items.any { it.id == "s1" } }

        controller.playNext(1, QueueKind.Album, "al2")
        await { handle.items.any { it.id == "x1" } }

        assertTrue(handle.items.first { it.id == "x1" }.albumContext)
    }

    @Test
    fun shuffledAlbumTracksKeepAlbumContext() {
        seedShuffledQueue(seed = 5L)

        assertTrue(handle.items.isNotEmpty())
        assertTrue(handle.items.all { it.albumContext })
    }

    @Test
    fun movingAnAlbumTrackKeepsItsAlbumGainContext() {
        seedAlbum(60, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await { handle.items.any { it.id == "s1" } }

        runBlocking { controller.move(0, 40) }
        await { controller.state.value.position == 40L }

        assertTrue(handle.items.first { it.id == "s1" }.albumContext)
        val (entry, _) = runBlocking { queues.snapshot().locate(40)!! }
        assertEquals(QueueKind.Album, entry.kind)
        assertEquals("al1", entry.refId)
    }

    @Test
    fun undoingARemovalRestoresTheTracksAlbumGainContext() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await { handle.items.any { it.id == "s2" } }

        runBlocking { controller.removeAt(1) }
        await { handle.items.none { it.id == "s2" } }

        runBlocking { controller.undo() }
        await { handle.items.any { it.id == "s2" } }

        assertTrue(handle.items.first { it.id == "s2" }.albumContext)
    }

    @Test
    fun movingAContextTrackAcrossUpNextKeepsPlayerAndQueueInSync() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { handle.items.any { it.id == "x1" } }

        runBlocking { controller.move(0, 3) }
        await { controller.state.value.position == 2L }

        val expected =
            runBlocking {
                val snapshot = queues.snapshot()
                (0 until snapshot.size).mapNotNull { queues.itemAt(snapshot, it)?.song?.id }
            }
        assertEquals(expected, handle.items.map { it.id })
        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun contextDragsWithAnUpNextBlockKeepPlayerAndQueueInSync() {
        seedAlbum(5, sourceId = 1)
        seedSong("x1", "al2")
        seedSong("x2", "al2")

        val pairs =
            listOf(
                0L to 3L,
                3L to 0L,
                0L to 6L,
                6L to 0L,
                3L to 4L,
                4L to 3L,
                4L to 6L,
                6L to 4L,
                1L to 2L,
                2L to 1L,
            )

        for ((from, to) in pairs) {
            controller.playAlbum(1, "al1", 0)
            await { handle.items.map { it.id } == listOf("s1", "s2", "s3", "s4", "s5") }
            controller.addToQueue(1, QueueKind.Song, "x1")
            controller.addToQueue(1, QueueKind.Song, "x2")
            await { handle.items.map { it.id } == listOf("s1", "x1", "x2", "s2", "s3", "s4", "s5") }

            runBlocking { controller.move(from, to) }

            val expected =
                runBlocking {
                    val snapshot = queues.snapshot()
                    (0 until snapshot.size).mapNotNull { queues.itemAt(snapshot, it)?.song?.id }
                }
            assertEquals(expected, handle.items.map { it.id })
            assertEquals(
                "s1",
                controller.state.value.item
                    ?.id,
            )
            assertEquals(expected.indexOf("s1").toLong(), controller.state.value.position)
        }
    }

    @Test
    fun draggingWithinTheContextRunsAroundTheBlockKeepsPlayerAndQueueInSync() {
        seedAlbum(5, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        runBlocking { controller.move(0, 1) }

        var expected =
            runBlocking {
                val snapshot = queues.snapshot()
                (0 until snapshot.size).mapNotNull { queues.itemAt(snapshot, it)?.song?.id }
            }
        assertEquals(expected, handle.items.map { it.id })
        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
        assertEquals(expected.indexOf("s3").toLong(), controller.state.value.position)

        runBlocking { controller.move(4, 5) }

        expected =
            runBlocking {
                val snapshot = queues.snapshot()
                (0 until snapshot.size).mapNotNull { queues.itemAt(snapshot, it)?.song?.id }
            }
        assertEquals(expected, handle.items.map { it.id })
        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
        assertEquals(expected.indexOf("s3").toLong(), controller.state.value.position)
    }

    @Test
    fun movingThePlayingUpNextTrackInTheBlockKeepsPlayerAndQueueInSync() {
        seedAlbum(5, sourceId = 1)
        seedSong("x1", "al2")
        seedSong("x2", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.addToQueue(1, QueueKind.Song, "x2")
        await { handle.items.map { it.id } == listOf("s1", "x1", "x2", "s2", "s3", "s4", "s5") }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        runBlocking { controller.move(1, 2) }

        val expected =
            runBlocking {
                val snapshot = queues.snapshot()
                (0 until snapshot.size).mapNotNull { queues.itemAt(snapshot, it)?.song?.id }
            }
        assertEquals(expected, handle.items.map { it.id })
        assertEquals(
            "x1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(expected.indexOf("x1").toLong(), controller.state.value.position)
    }

    @Test
    fun draggingAContextTrackWhileAnUpNextTrackPlaysKeepsPlayerAndQueueInSync() {
        seedAlbum(5, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        runBlocking { controller.move(0, 6) }

        val expected =
            runBlocking {
                val snapshot = queues.snapshot()
                (0 until snapshot.size).mapNotNull { queues.itemAt(snapshot, it)?.song?.id }
            }
        assertEquals(expected, handle.items.map { it.id })
        assertEquals(
            "x1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(expected.indexOf("x1").toLong(), controller.state.value.position)
    }

    @Test
    fun movingAContextTrackAcrossUpNextFarFromTheWindowKeepsPlayerAndQueueInSync() {
        seedAlbum(60, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 30)
        await {
            controller.state.value.item
                ?.id == "s31"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { handle.items.any { it.id == "x1" } }

        runBlocking { controller.move(0, 59) }

        val expected =
            runBlocking {
                val snapshot = queues.snapshot()
                (0 until snapshot.size).mapNotNull { queues.itemAt(snapshot, it)?.song?.id }
            }
        val current = expected.indexOf("s31")
        await { controller.state.value.position == current.toLong() }

        val first = (current - 25).coerceAtLeast(0)
        val last = (current + 25).coerceAtMost(expected.lastIndex)
        assertEquals(expected.subList(first, last + 1), handle.items.map { it.id })
        assertEquals(
            "s31",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun tappingAContextTrackWhileAQueuedTrackPlaysKeepsTheQueue() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        controller.playAt(3)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        assertFalse(runBlocking { queues.snapshot().upNext }.isEmpty())
    }

    @Test
    fun previousFromAQueuedTrackReturnsToTheContextWithoutConsuming() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        controller.previous()
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        assertEquals("x1", runBlocking { controller.upcomingItem()?.id })
    }

    @Test
    fun startingANewContextClearsTheQueue() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        assertTrue(runBlocking { queues.snapshot().upNext }.isEmpty())
    }

    @Test
    fun skippingPastTheQueueBringsItBackBehindTheCurrentTrack() {
        seedAlbum(4, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        controller.playAt(4)
        await {
            controller.state.value.item
                ?.id == "s4"
        }

        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }
    }

    @Test
    fun goingBackInTheContextBringsTheQueueBackWithIt() {
        seedAlbum(4, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")

        controller.previous()
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }
    }

    @Test
    fun togglingShuffleKeepsTheQueueBehindTheCurrentTrack() {
        seedAlbum(4, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")

        controller.toggleShuffle()
        await { controller.state.value.shuffle }

        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }
    }

    @Test
    fun skippingPastTheBlockAfterConsumingKeepsGoing() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")
        seedSong("x2", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.addToQueue(1, QueueKind.Song, "x2")

        controller.playAt(2)
        await {
            controller.state.value.item
                ?.id == "x2"
        }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "s3"
        }
    }

    @Test
    fun removingThePlayingQueuedTrackAdvancesPastADuplicateInTheContext() {
        seedAlbum(4, sourceId = 1)
        seedSong("y1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        // "s2" is both queued and in the context; removing the queued copy must advance to the
        // next queued track, not jump to the identical song in the context.
        controller.addToQueue(1, QueueKind.Song, "s2")
        controller.addToQueue(1, QueueKind.Song, "y1")
        await { runBlocking { controller.upcomingItem()?.id } == "s2" }
        controller.playAt(1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        runBlocking { controller.removeAt(1) }

        await {
            controller.state.value.item
                ?.id == "y1"
        }
    }

    @Test
    fun movingWithADuplicateInTheContextKeepsThePlayingCopy() {
        seedAlbum(4, sourceId = 1)
        runBlocking { queues.replace(listOf(queues.albumEntry(1, "al1"), queues.songEntry(1, "s2"))) }
        controller.connect()
        await { controller.state.value.item != null }
        // Context is s1,s2,s3,s4,s2; play the second copy.
        controller.playAt(4)
        await { controller.state.value.position == 4L }

        runBlocking { controller.move(0, 3) }

        val snapshot = runBlocking { queues.snapshot() }
        val playing = controller.state.value.position!!
        assertTrue(runBlocking { queues.itemAt(snapshot, playing)?.song?.id } == "s2")
        // Still the second copy (flat index 4), not the first.
        assertEquals(4L, snapshot.flatContext(snapshot.contextPlay(playing)))
    }

    @Test
    fun removingAnotherTrackWithADuplicateInTheContextKeepsThePlayingCopy() {
        seedAlbum(4, sourceId = 1)
        runBlocking { queues.replace(listOf(queues.albumEntry(1, "al1"), queues.songEntry(1, "s2"))) }
        controller.connect()
        await { controller.state.value.item != null }
        controller.playAt(4)
        await { controller.state.value.position == 4L }

        runBlocking { controller.removeAt(0) }

        val snapshot = runBlocking { queues.snapshot() }
        val playing = controller.state.value.position!!
        assertTrue(runBlocking { queues.itemAt(snapshot, playing)?.song?.id } == "s2")
        assertEquals(3L, snapshot.flatContext(snapshot.contextPlay(playing)))
    }

    @Test
    fun playNextFromInsideTheBlockGoesAfterTheCurrentTrack() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")
        seedSong("x2", "al2")
        seedSong("x3", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.addToQueue(1, QueueKind.Song, "x2")
        controller.playAt(2)
        await {
            controller.state.value.item
                ?.id == "x2"
        }

        controller.playNext(1, QueueKind.Song, "x3")
        await {
            controller.state.value.item
                ?.id == "x2"
        }
        await { runBlocking { controller.upcomingItem()?.id } == "x3" }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "x3"
        }
    }

    @Test
    fun removingAContextTrackUnderTheBlockKeepsTheCursorOnThePlayingTrack() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        runBlocking { controller.removeAt(0) }
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        val snapshot = runBlocking { queues.snapshot() }
        assertEquals(runBlocking { queues.combinedIndexOf(snapshot, "x1") }, controller.state.value.position)
    }

    @Test
    fun restoringKeepsTheSavedPositionWhenTheAnchorMoves() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")
        seedSong("x2", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.addToQueue(1, QueueKind.Song, "x2")
        controller.playAt(2)
        await {
            controller.state.value.item
                ?.id == "x2"
        }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        runBlocking { queues.setPosition(12_000L) }

        val restoredHandle = FakePlayerHandle()
        val restored = controllerOn(dispatcher, restoredHandle)
        restored.connect()
        await {
            restored.state.value.item
                ?.id == "s2"
        }

        assertEquals(12_000L, restored.positionMs.value)
    }

    @Test
    fun nextOnTheLastQueuedTrackDoesNotStrandIt() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        controller.next()
        Thread.sleep(200)

        assertFalse(runBlocking { queues.snapshot().upNext }.isEmpty())
        assertEquals(
            "x1",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun reanchoringBumpsTheLayoutVersion() {
        seedAlbum(4, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        val before = controller.state.value.layout

        controller.playAt(4)
        await {
            controller.state.value.item
                ?.id == "s4"
        }

        assertTrue(controller.state.value.layout > before)
    }

    @Test
    fun previousFromADeepQueuedTrackGoesBackWithoutConsuming() {
        seedAlbum(3, sourceId = 1)
        seedSong("q1", "al2")
        seedSong("q2", "al2")
        seedSong("q3", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "q1")
        controller.addToQueue(1, QueueKind.Song, "q2")
        controller.addToQueue(1, QueueKind.Song, "q3")
        await { runBlocking { controller.upcomingItem()?.id } == "q1" }

        controller.playAt(2)
        await {
            controller.state.value.item
                ?.id == "q2"
        }

        controller.previous()
        await {
            controller.state.value.item
                ?.id == "q1"
        }
        await { runBlocking { controller.upcomingItem()?.id } == "q2" }
    }

    @Test
    fun previousFromAQueuedTrackDoesNotConsumeItWithAnEagerDispatcher() {
        seedAlbum(3, sourceId = 1)
        seedSong("q1", "al2")
        seedSong("q2", "al2")
        seedSong("q3", "al2")
        val eagerHandle = FakePlayerHandle()
        val inline =
            object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(
                    context: kotlin.coroutines.CoroutineContext,
                    block: Runnable,
                ) = block.run()
            }
        val eager = controllerOn(inline, eagerHandle)

        eager.playAlbum(1, "al1", 0)
        await {
            eager.state.value.item
                ?.id == "s1"
        }
        eager.addToQueue(1, QueueKind.Song, "q1")
        eager.addToQueue(1, QueueKind.Song, "q2")
        eager.addToQueue(1, QueueKind.Song, "q3")
        await { runBlocking { eager.upcomingItem()?.id } == "q1" }

        eager.playAt(2)
        await {
            eager.state.value.item
                ?.id == "q2"
        }

        eager.previous()
        await {
            eager.state.value.item
                ?.id == "q1"
        }
        Thread.sleep(300)
        assertEquals(
            "q1",
            eager.state.value.item
                ?.id,
        )
        assertEquals("q2", runBlocking { eager.upcomingItem()?.id })
    }

    @Test
    fun movingAQueuedTrackBeforeTheCurrentDoesNotConsumeIt() {
        seedAlbum(3, sourceId = 1)
        seedSong("q1", "al2")
        seedSong("q2", "al2")
        seedSong("q3", "al2")
        val eagerHandle = FakePlayerHandle()
        val inline =
            object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(
                    context: kotlin.coroutines.CoroutineContext,
                    block: Runnable,
                ) = block.run()
            }
        val eager = controllerOn(inline, eagerHandle)

        eager.playAlbum(1, "al1", 0)
        await {
            eager.state.value.item
                ?.id == "s1"
        }
        eager.addToQueue(1, QueueKind.Song, "q1")
        eager.addToQueue(1, QueueKind.Song, "q2")
        eager.addToQueue(1, QueueKind.Song, "q3")
        await { runBlocking { eager.upcomingItem()?.id } == "q1" }
        eager.playAt(2)
        await {
            eager.state.value.item
                ?.id == "q2"
        }

        runBlocking { eager.move(3, 2) }
        Thread.sleep(300)

        assertEquals(
            "q2",
            eager.state.value.item
                ?.id,
        )
        assertEquals(3, runBlocking { queues.snapshot().upNext.size })
    }

    @Test
    fun movingAQueuedTrackFromAnotherAlbumBeforeTheCurrentDoesNotConsumeIt() {
        seedAlbum(3, sourceId = 1)
        seedSong("b1", "al2")
        seedSong("b2", "al2")
        seedSong("c1", "al3")
        val eagerHandle = FakePlayerHandle()
        val inline =
            object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(
                    context: kotlin.coroutines.CoroutineContext,
                    block: Runnable,
                ) = block.run()
            }
        val eager = controllerOn(inline, eagerHandle)

        eager.playAlbum(1, "al1", 0)
        await {
            eager.state.value.item
                ?.id == "s1"
        }
        eager.addToQueue(1, QueueKind.Album, "al2")
        eager.addToQueue(1, QueueKind.Song, "c1")
        await { runBlocking { eager.upcomingItem()?.id } == "b1" }

        eager.playAt(2)
        await {
            eager.state.value.item
                ?.id == "b2"
        }

        runBlocking { eager.move(3, 2) }
        Thread.sleep(300)

        assertEquals(
            "b2",
            eager.state.value.item
                ?.id,
        )
        assertEquals(3L, runBlocking { queues.snapshot().upNextSize })
    }

    @Test
    fun movingAQueuedTrackBeforeTheCurrentConsumesTheRightTrackOnSkip() {
        seedAlbum(3, sourceId = 1)
        seedSong("b1", "al2")
        seedSong("b2", "al2")
        seedSong("c1", "al3")
        val eagerHandle = FakePlayerHandle()
        val inline =
            object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(
                    context: kotlin.coroutines.CoroutineContext,
                    block: Runnable,
                ) = block.run()
            }
        val eager = controllerOn(inline, eagerHandle)

        eager.playAlbum(1, "al1", 0)
        await {
            eager.state.value.item
                ?.id == "s1"
        }
        eager.addToQueue(1, QueueKind.Album, "al2")
        eager.addToQueue(1, QueueKind.Song, "c1")
        await { runBlocking { eager.upcomingItem()?.id } == "b1" }
        eager.playAt(1)
        await {
            eager.state.value.item
                ?.id == "b1"
        }

        runBlocking { eager.move(3, 1) }
        await {
            eager.state.value.item
                ?.id == "b1"
        }

        eagerHandle.advanceTo(eagerHandle.currentIndex + 1)
        await {
            eager.state.value.item
                ?.id == "b2"
        }

        val queued = runBlocking { queues.snapshot().upNext.map { it.entry.refId } }
        assertTrue("c1" in queued)
    }

    @Test
    fun naturallyAdvancingOutOfAQueuedTrackDoesNotReloadTheWindow() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        handle.operations.clear()
        handle.advanceTo(handle.currentIndex + 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        assertFalse(handle.operations.any { it.startsWith("setWindow") })
    }

    @Test
    fun clearingTheQueueResumesTheContext() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        controller.clearUpNext()
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        assertTrue(runBlocking { queues.snapshot().upNext }.isEmpty())
    }

    @Test
    fun clearingTheQueueWhileOnTheContextKeepsPlaying() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        controller.clearUpNext()
        Thread.sleep(200)

        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
        assertTrue(runBlocking { queues.snapshot().upNext }.isEmpty())
    }

    @Test
    fun movingAFarQueuedTrackDoesNotReloadTheWindow() {
        seedAlbum(3, sourceId = 1)
        seedAlbumTracks("al2", 60)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Album, "al2")
        await { runBlocking { controller.upcomingItem()?.id } == "al2-b1" }

        handle.operations.clear()
        runBlocking { controller.move(50, 2) }
        Thread.sleep(300)

        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
        assertFalse(handle.operations.any { it.startsWith("setWindow") })
    }

    @Test
    fun removingTheLastContextTrackWithAQueuedTrackKeepsTheQueue() {
        seedAlbum(1, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        runBlocking { controller.removeAt(0) }
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        val snapshot = runBlocking { queues.snapshot() }
        assertEquals(1L, snapshot.size)
        assertTrue(runBlocking { queues.range(snapshot, 0, 0) }.isNotEmpty())
    }

    @Test
    fun movingTheAnchorKeepsThePlayingTrackPositionInSync() {
        seedAlbum(4, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        runBlocking { controller.move(1, 0) }
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        val snapshot = runBlocking { queues.snapshot() }
        assertEquals(runBlocking { queues.combinedIndexOf(snapshot, "x1") }, controller.state.value.position)
    }

    @Test
    fun removingThePlayingAnchorTrackPlaysTheQueuedTrackNext() {
        seedAlbum(4, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        runBlocking { controller.removeAt(1) }
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        val snapshot = runBlocking { queues.snapshot() }
        assertEquals(runBlocking { queues.combinedIndexOf(snapshot, "x1") }, controller.state.value.position)
    }

    @Test
    fun movingThePlayingContextTrackStillResolvesAnAlbumTitle() {
        seedAlbum(3, sourceId = 1)
        runBlocking {
            db.libraryDao().upsertAlbums(
                listOf(
                    Album(
                        sourceId = 1,
                        id = "al1",
                        artistId = "ar1",
                        name = "Album",
                        albumArtist = "Artist",
                        created = 0,
                        coverArt = null,
                        genre = null,
                        year = null,
                        starred = null,
                        songCount = 3,
                    ),
                ),
            )
        }

        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        runBlocking { controller.move(1, 0) }
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        assertEquals("Album", runBlocking { controller.sourceTitle(controller.state.value.context, resources) })
    }

    @Test
    fun nextFollowsTheReorderedQueue() {
        seedAlbum(3, sourceId = 1)
        seedSong("q1", "al2")
        seedSong("q2", "al2")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.addToQueue(1, QueueKind.Song, "q1")
        controller.addToQueue(1, QueueKind.Song, "q2")
        await { runBlocking { controller.upcomingItem()?.id } == "q1" }

        runBlocking { controller.move(2, 1) }
        await { runBlocking { controller.upcomingItem()?.id } == "q2" }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "q2"
        }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "q1"
        }
        controller.next()
        await {
            controller.state.value.item
                ?.id == "s2"
        }
    }

    @Test
    fun theDurationUsesTheNextTracksMetadataWhileItLoads() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        handle.duration = 284_000
        handle.emitEvents()
        await { controller.state.value.durationMs == 284_000L }

        handle.duration = 0
        controller.next()
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        assertEquals(100_000L, controller.state.value.durationMs)
    }

    @Test
    fun theLastTrackStillEnablesNext() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        assertTrue(controller.state.value.hasNext)
        assertTrue(controller.state.value.hasPrevious)
    }

    @Test
    fun thePlayerReportsStoppedWhenTheQueueEnds() {
        seedAlbum(1, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }

        handle.finish()
        handle.emitEvents()
        await { !controller.state.value.isPlaying }

        assertFalse(controller.state.value.isPlaying)
    }

    @Test
    fun togglingPlayAfterTheQueueEndedRestartsTheCurrentTrack() {
        seedAlbum(1, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }

        handle.finish()
        await { !controller.state.value.isPlaying }

        handle.operations.clear()
        controller.togglePlayPause()
        await { controller.state.value.isPlaying }

        assertEquals(listOf("seekToIndex(0)", "play"), handle.operations)
    }

    @Test
    fun tappingPauseWhileBufferingPauses() {
        seedAlbum(1, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }

        handle.startBuffering()
        handle.operations.clear()
        controller.togglePlayPause()
        await { handle.operations.contains("pause") }

        assertEquals(listOf("pause"), handle.operations)
    }

    @Test
    fun waitingReasonsFollowThePlayerAndPauseClearsThem() {
        seedAlbum(1, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }
        handle.startBuffering()
        await { controller.state.value.waiting == PlaybackWaiting.Preparing }
        handle.positionMs = 1000
        handle.emitEvents()
        await { controller.state.value.waiting == PlaybackWaiting.Buffering }
        handle.fail(UiMessage(R.string.playback_error_network))
        await { controller.state.value.waiting == PlaybackWaiting.Reconnecting }
        controller.togglePlayPause()
        await { controller.state.value.waiting == null }
        assertFalse(handle.playWhenReady)
    }

    @Test
    fun bufferingIsOnlyReportedAfterItPersists() {
        seedAlbum(1, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }

        handle.startBuffering()
        runBlocking { withContext(dispatcher) { } }
        assertFalse("buffering must be debounced, not reported immediately", controller.state.value.isBuffering)

        await { controller.state.value.isBuffering }

        handle.becomeReady()
        await { !controller.state.value.isBuffering }
    }

    @Test
    fun playbackErrorsAreShownAsAToast() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { handle.operations.contains("play") }

        handle.fail(UiMessage(R.string.playback_error_network))
        await { messages.isNotEmpty() }

        assertEquals(listOf("Can't reach the server. Check your connection."), messages.toList())
    }

    @Test
    fun networkErrorsAreReportedWithAFriendlyMessage() {
        val failed = PlaybackException("net", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        val timeout = PlaybackException("net", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        val refused = PlaybackException("http", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)

        assertEquals("Can't reach the server. Check your connection.", playbackErrorMessage(failed).resolve(resources))
        assertEquals("Can't reach the server. Check your connection.", playbackErrorMessage(timeout).resolve(resources))
        assertEquals("The server refused to stream this track.", playbackErrorMessage(refused).resolve(resources))
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun onlyItemSpecificErrorsCountAsUnplayable() {
        fun http(status: Int) =
            PlaybackException(
                "http",
                androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
                    status,
                    null,
                    null,
                    emptyMap(),
                    androidx.media3.datasource.DataSpec(android.net.Uri.EMPTY),
                    ByteArray(0),
                ),
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            )

        fun code(errorCode: Int) = playbackFailure(PlaybackException("e", null, errorCode))
        assertEquals(PlaybackFailure.Unplayable, playbackFailure(http(404)))
        assertEquals(PlaybackFailure.Unplayable, playbackFailure(http(410)))
        assertEquals(PlaybackFailure.Other, playbackFailure(http(401)))
        assertEquals(PlaybackFailure.Other, playbackFailure(http(403)))
        assertEquals(PlaybackFailure.Other, playbackFailure(http(500)))
        assertEquals(PlaybackFailure.Other, code(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertEquals(PlaybackFailure.Unplayable, code(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
        assertEquals(PlaybackFailure.Unplayable, code(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
        assertEquals(PlaybackFailure.Unplayable, code(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertEquals(PlaybackFailure.Network, code(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertEquals(PlaybackFailure.Other, code(PlaybackException.ERROR_CODE_UNSPECIFIED))
    }

    private fun failUnplayable() = handle.failItem(UiMessage(R.string.playback_error_refused), PlaybackFailure.Unplayable)

    @Test
    fun anUnplayableTrackIsSkippedAndPlaybackContinues() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1" && handle.playWhenReady
        }

        failUnplayable()
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        assertTrue(handle.playWhenReady)
        await { messages.isNotEmpty() }
        assertEquals(listOf("Couldn't play “Song 1”, so it was skipped."), messages.toList())
    }

    @Test
    fun aRunOfUnplayableTracksStopsAfterFiveSkips() {
        seedAlbum(10, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1" && handle.playWhenReady
        }

        for (track in 2..6) {
            failUnplayable()
            await {
                controller.state.value.item
                    ?.id == "s$track"
            }
        }
        failUnplayable()
        await { !handle.playWhenReady }

        assertEquals(
            "s6",
            controller.state.value.item
                ?.id,
        )
        await { messages.size == 2 }
        assertEquals(
            listOf(
                "Couldn't play “Song 1”, so it was skipped.",
                "Playback stopped: several tracks in a row couldn't be played.",
            ),
            messages.toList(),
        )
    }

    @Test
    fun aTrackThatPlaysStartsANewRun() {
        seedAlbum(10, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1" && handle.playWhenReady
        }
        for (track in 2..6) {
            failUnplayable()
            await {
                controller.state.value.item
                    ?.id == "s$track"
            }
        }

        handle.becomeReady()
        failUnplayable()
        await {
            controller.state.value.item
                ?.id == "s7"
        }

        assertTrue(handle.playWhenReady)
        await { messages.size == 2 }
        assertEquals("Couldn't play “Song 6”, so it was skipped.", messages.last())
    }

    @Test
    fun otherFailuresAndTheLastTrackAreReportedWithoutSkipping() {
        seedAlbum(2, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1" && handle.playWhenReady
        }

        handle.failItem(UiMessage(R.string.playback_error_refused), PlaybackFailure.Other)
        await { messages.size == 1 }
        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )

        controller.next()
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        failUnplayable()
        await { messages.size == 2 }

        assertEquals(
            "s2",
            controller.state.value.item
                ?.id,
        )
        assertEquals("The server refused to stream this track.", messages.last())
    }

    @Test
    fun startingAnEmptyQueueStopsThePlayer() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await { handle.items.isNotEmpty() }

        controller.playAlbum(1, "missing", 0)
        await { handle.operations.contains("clear") }

        assertTrue(handle.items.isEmpty())
        assertEquals(null, controller.state.value.item)
    }

    @Test
    fun restoringAQueueFromAnotherSourceStopsIt() {
        seedAlbum(3, sourceId = 1)
        seedAlbum(3, sourceId = 2)
        runBlocking {
            queues.replace(listOf(QueueEntry(position = 0, sourceId = 2, kind = QueueKind.Album, refId = "al1")))
        }

        controller.connect()
        await { handle.operations.contains("clear") }

        assertFalse(handle.operations.any { it.startsWith("setWindow") })
        assertTrue(handle.items.isEmpty())
        assertEquals(null, controller.state.value.item)
    }

    @Test
    fun stateCarriesTheQueueContext() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.item != null }

        assertEquals(QueueContext(QueueKind.Album, 1, "al1"), controller.state.value.context)
        assertTrue(controller.state.value.isPlaying)
        assertTrue(controller.state.value.hasNext)
        assertTrue(controller.state.value.hasPrevious)
    }

    @Test
    fun jumpingToAVisibleItemSeeksWithinTheWindow() {
        seedAlbum(60, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.playAt(10)
        await { controller.state.value.position == 10L }

        assertTrue(handle.operations.contains("seekToIndex(10)"))
        assertEquals(
            "s11",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun jumpingOutsideTheWindowReloadsAroundTheTarget() {
        seedAlbum(60, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.playAt(40)
        await {
            controller.state.value.item
                ?.id == "s41"
        }

        assertEquals(40L, controller.state.value.position)
        assertTrue(handle.operations.any { it.startsWith("setWindow") })
        assertTrue(controller.state.value.hasPrevious)
    }

    @Test
    fun removingTheCurrentTrackPlaysTheNextOne() {
        seedAlbum(5, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        runBlocking { controller.removeAt(0) }
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        assertEquals(0L, controller.state.value.position)
        assertTrue(handle.operations.any { it.startsWith("setWindow") })
        assertTrue(controller.state.value.hasPrevious)
    }

    @Test
    fun removingALaterTrackKeepsTheCurrentOne() {
        seedAlbum(5, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        runBlocking { controller.removeAt(3) }
        await { handle.itemCount == 4 }

        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(listOf("s1", "s2", "s3", "s5"), handle.items.map { it.id })
    }

    @Test
    fun movingATrackReordersTheWindow() {
        seedAlbum(4, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        runBlocking { controller.move(0, 2) }
        await { controller.state.value.position == 2L }

        assertEquals(listOf("s2", "s3", "s1", "s4"), handle.items.map { it.id })
        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun movingALaterTrackBeforeTheCurrentShiftsTheCursor() {
        seedAlbum(4, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        runBlocking { controller.move(3, 0) }
        await { controller.state.value.position == 3L }

        assertEquals(listOf("s4", "s1", "s2", "s3"), handle.items.map { it.id })
        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun movingTracksFarFromThePlayingOneDoesNotReloadTheWindow() {
        seedAlbum(100, sourceId = 1)

        controller.playAlbum(1, "al1", 50)
        await {
            controller.state.value.item
                ?.id == "s51"
        }
        handle.operations.clear()

        runBlocking { controller.move(80, 90) }

        assertEquals(
            "s51",
            controller.state.value.item
                ?.id,
        )
        assertEquals(50L, controller.state.value.position)
        assertFalse(handle.operations.any { it.startsWith("setWindow") })
    }

    @Test
    fun movingATrackAcrossTheWindowKeepsPlaying() {
        seedAlbum(100, sourceId = 1)

        controller.playAlbum(1, "al1", 50)
        await {
            controller.state.value.item
                ?.id == "s51"
        }
        handle.operations.clear()

        runBlocking { controller.move(10, 90) }

        assertEquals(
            "s51",
            controller.state.value.item
                ?.id,
        )
        assertFalse(handle.operations.any { it.startsWith("setWindow") })
    }

    @Test
    fun undoRestoresARemovedTrack() {
        seedAlbum(5, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        runBlocking { controller.removeAt(3) }
        await { handle.itemCount == 4 }

        runBlocking { controller.undo() }
        await { handle.itemCount == 5 }

        assertEquals(listOf("s1", "s2", "s3", "s4", "s5"), handle.items.map { it.id })
        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
        assertEquals(2L, controller.state.value.position)
    }

    @Test
    fun undoRestoresAReorderedQueue() {
        seedAlbum(4, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        runBlocking { controller.move(0, 2) }
        await { handle.items.map { it.id } == listOf("s2", "s3", "s1", "s4") }

        runBlocking { controller.undo() }
        await { handle.items.map { it.id } == listOf("s1", "s2", "s3", "s4") }

        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(0L, controller.state.value.position)
    }

    @Test
    fun undoOfARemovalDoesNotReloadTheWindow() {
        seedAlbum(5, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        runBlocking { controller.removeAt(3) }
        await { handle.itemCount == 4 }
        handle.operations.clear()

        runBlocking { controller.undo() }
        await { handle.itemCount == 5 }

        assertTrue(handle.operations.contains("insertAt(3, s4)"))
        assertFalse(handle.operations.any { it.startsWith("setWindow") })
    }

    @Test
    fun undoOfAReorderDoesNotReloadTheWindow() {
        seedAlbum(4, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        runBlocking { controller.move(0, 2) }
        await { handle.items.map { it.id } == listOf("s2", "s3", "s1", "s4") }
        handle.operations.clear()

        runBlocking { controller.undo() }
        await { handle.items.map { it.id } == listOf("s1", "s2", "s3", "s4") }

        assertTrue(handle.operations.contains("move(2, 0)"))
        assertFalse(handle.operations.any { it.startsWith("setWindow") })
    }

    @Test
    fun startingANewQueueClearsTheUndo() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        runBlocking { controller.removeAt(1) }
        await { handle.itemCount == 2 }

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        runBlocking { controller.undo() }

        assertEquals(listOf("s1", "s2", "s3"), handle.items.map { it.id })
    }

    @Test
    fun shuffleKeepsTheCurrentTrackAndRestoresTheOriginalOrder() {
        seedAlbum(5, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        controller.toggleShuffle()
        await { controller.state.value.shuffle }

        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
        val shuffled = runBlocking { queues.snapshot() }
        assertEquals("s3", runBlocking { queues.itemAt(shuffled, controller.state.value.position!!)?.song?.id })

        controller.toggleShuffle()
        await { !controller.state.value.shuffle }

        assertEquals(2L, controller.state.value.position)
        assertEquals(listOf("s1", "s2", "s3", "s4", "s5"), handle.items.map { it.id })
        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun removingATrackWhileShuffledKeepsTheCurrentTrackPlaying() {
        seedAlbum(6, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        controller.toggleShuffle()
        await { controller.state.value.shuffle }
        val currentId =
            controller.state.value.item!!
                .id
        val removeAt = (controller.state.value.position!! + 1) % 6

        runBlocking { controller.removeAt(removeAt) }
        await {
            controller.state.value.item
                ?.id == currentId && controller.state.value.shuffle
        }

        assertTrue(handle.items.map { it.id }.contains(currentId))
        val remaining =
            runBlocking {
                val snap = queues.snapshot()
                (0 until snap.size).mapNotNull { queues.itemAt(snap, it)?.song?.id }
            }
        assertEquals(5, remaining.size)
        assertEquals(5, remaining.distinct().size)
    }

    @Test
    fun removingThePlayingTrackWhileShuffledLeavesTheBlockReachable() {
        seedAlbum(6, sourceId = 1)
        seedSong("x1", "al2")
        runBlocking {
            queues.replace(listOf(queues.albumEntry(1, "al1")))
            queues.setShuffle(2024L)
            queues.setCursor(0)
        }
        controller.connect()
        await { controller.state.value.item != null && controller.state.value.shuffle }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        val current = controller.state.value.position!!
        runBlocking { controller.removeAt(current) }

        // The block was queued behind the removed track, so it takes the slot and plays now.
        await {
            controller.state.value.item
                ?.id == "x1"
        }
        val after = runBlocking { queues.snapshot() }
        assertTrue(after.shuffled)
        assertEquals(
            "x1",
            runBlocking { queues.itemAt(after, controller.state.value.position!!)?.song?.id },
        )
    }

    @Test
    fun removingTheAnchorWhilePlayingABlockTrackKeepsTheBlockInPlace() {
        seedShuffledQueue(seed = 5L)
        seedSong("x1", "al2")
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        controller.playAt(1)
        await {
            controller.state.value.item
                ?.id == "x1"
        }
        val before = runBlocking { queues.snapshot() }

        runBlocking { controller.removeAt(before.anchorPlay) }

        val after = runBlocking { queues.snapshot() }
        assertEquals(-1L, after.anchorPlay)
        assertEquals("x1", runBlocking { queues.itemAt(after, 0)?.song?.id })
        assertEquals(
            "x1",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun removingThePlayingTrackWhileShuffledPlaysTheNextShuffledTrack() {
        seedShuffledQueue(seed = 12345L)
        val orderBefore = resolvedIds()
        val current = controller.state.value.position!!
        val expected = orderBefore.toMutableList().apply { removeAt(current.toInt()) }[current.toInt()]

        runBlocking { controller.removeAt(current) }

        await {
            controller.state.value.item
                ?.id == expected
        }
        val after = runBlocking { queues.snapshot() }
        assertEquals(expected, runBlocking { queues.itemAt(after, controller.state.value.position!!)?.song?.id })
    }

    @Test
    fun clearUpcomingKeepsThePlayingTrackAndUndoRestoresTheWholeQueue() {
        seedAlbum(60, sourceId = 1)
        controller.playAlbum(1, "al1", 30)
        await {
            controller.state.value.item
                ?.id == "s31" && controller.state.value.canClearUpcoming
        }
        handle.positionMs = 12345
        handle.operations.clear()

        assertTrue(runBlocking { controller.clearUpcoming() })

        assertEquals(31L, runBlocking { queues.snapshot().size })
        assertEquals(
            "s31",
            controller.state.value.item
                ?.id,
        )
        assertEquals(12345L, handle.currentPositionMs)
        assertTrue(handle.playWhenReady)
        assertEquals(handle.itemCount - 1, handle.currentIndex)
        assertFalse(handle.operations.contains("prepare"))
        assertFalse(controller.state.value.canClearUpcoming)
        assertFalse(runBlocking { controller.clearUpcoming() })
        runBlocking { controller.undo() }
        assertEquals(60L, runBlocking { queues.snapshot().size })
        assertEquals(
            "s31",
            controller.state.value.item
                ?.id,
        )
        assertEquals(12345L, handle.currentPositionMs)
        assertTrue(controller.state.value.canClearUpcoming)
    }

    @Test
    fun clearUpcomingInsideAPausedManualBlockKeepsCurrentAndUndoRestoresBothParts() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")
        seedSong("x2", "al2")
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.item != null }
        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.addToQueue(1, QueueKind.Song, "x2")
        await { runBlocking { queues.snapshot().size } == 5L }
        runBlocking { controller.playAt(1) }
        await {
            controller.state.value.item
                ?.id == "x1"
        }
        controller.togglePlayPause()
        await { !handle.playWhenReady }
        handle.positionMs = 9876

        assertTrue(runBlocking { controller.clearUpcoming() })
        assertEquals(
            "x1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(2L, runBlocking { queues.snapshot().size })
        assertFalse(handle.playWhenReady)
        assertEquals(9876L, handle.currentPositionMs)
        runBlocking { controller.undo() }
        assertEquals(5L, runBlocking { queues.snapshot().size })
        assertEquals(
            "x1",
            controller.state.value.item
                ?.id,
        )
        assertFalse(handle.playWhenReady)
        assertEquals(9876L, handle.currentPositionMs)
    }

    @Test
    fun clearUpcomingWhileShuffledKeepsCurrentAndUndoRestoresExactOrder() {
        seedShuffledQueue(seed = 7L)
        controller.playAt(2)
        await { controller.state.value.position == 2L }
        val before = resolvedIds()
        val current =
            controller.state.value.item!!
                .id
        handle.positionMs = 9876
        assertTrue(controller.state.value.canClearUpcoming)
        assertTrue(runBlocking { controller.clearUpcoming() })
        assertEquals(before.take(3), resolvedIds())
        assertEquals(
            current,
            controller.state.value.item!!
                .id,
        )
        assertEquals(9876L, handle.currentPositionMs)
        assertTrue(controller.state.value.shuffle)
        assertFalse(controller.state.value.canClearUpcoming)
        runBlocking { controller.undo() }
        assertEquals(before, resolvedIds())
        assertEquals(
            current,
            controller.state.value.item!!
                .id,
        )
        assertEquals(9876L, handle.currentPositionMs)
        assertTrue(controller.state.value.shuffle)
    }

    @Test
    fun shuffledClearUndoRestoresSparseRemovalsAndPausePosition() {
        seedShuffledQueue(seed = 7L, count = 8)
        runBlocking { controller.removeAt(7) }
        controller.playAt(2)
        await { controller.state.value.position == 2L }
        controller.togglePlayPause()
        await { !handle.playWhenReady }
        handle.positionMs = 12345
        val before = runBlocking { queues.snapshot() }
        val ids = resolvedIds()
        assertTrue(runBlocking { controller.clearUpcoming() })
        assertEquals(ids.take(3), resolvedIds())
        assertFalse(handle.playWhenReady)
        runBlocking { controller.undo() }
        val restored = runBlocking { queues.snapshot() }
        assertEquals(ids, resolvedIds())
        assertEquals(before.shuffle!!.domain, restored.shuffle!!.domain)
        assertEquals(before.shuffle.encodeRemoved(), restored.shuffle.encodeRemoved())
        assertEquals(12345L, handle.currentPositionMs)
        assertFalse(handle.playWhenReady)
        assertTrue(runBlocking { controller.clearUpcoming() })
        val retained = resolvedIds()
        controller.toggleShuffle()
        await { !controller.state.value.shuffle }
        assertEquals(retained, resolvedIds())
    }

    @Test
    fun undoClearingTheBlockRestoresShuffleAndKeepsPausedContextPosition() {
        seedShuffledQueue(seed = 7L)
        controller.addToQueue(1, QueueKind.Song, "s1")
        await { runBlocking { controller.upcomingItem()?.id } == "s1" }
        val before = runBlocking { queues.snapshot() }
        val currentId =
            controller.state.value.item
                ?.id
        handle.positionMs = 12345
        if (handle.playWhenReady) controller.togglePlayPause()
        await { !handle.playWhenReady }
        val layout = controller.state.value.layout

        controller.clearUpNext()
        await { controller.state.value.layout > layout }
        assertTrue(runBlocking { queues.snapshot().upNext.isEmpty() })
        runBlocking { controller.undo() }

        val restored = runBlocking { queues.snapshot() }
        assertEquals(before.shuffleSeed, restored.shuffleSeed)
        assertEquals(before.upNextAnchor, restored.upNextAnchor)
        assertEquals(before.upNext.map { it.entry.refId }, restored.upNext.map { it.entry.refId })
        assertEquals(
            currentId,
            controller.state.value.item
                ?.id,
        )
        assertEquals(12345L, handle.currentPositionMs)
        assertFalse(handle.playWhenReady)
    }

    @Test
    fun clearingAPausedPlayingBlockStaysPausedAndUndoRestoresItsPosition() {
        seedAlbum(3, sourceId = 1)
        seedSong("x1", "al2")
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.item != null }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        runBlocking { controller.playAt(1) }
        await {
            controller.state.value.item
                ?.id == "x1"
        }
        handle.positionMs = 9876
        controller.togglePlayPause()
        await { !handle.playWhenReady }

        controller.clearUpNext()
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        assertFalse(handle.playWhenReady)
        runBlocking { controller.undo() }

        assertEquals(
            "x1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(9876L, handle.currentPositionMs)
        assertFalse(handle.playWhenReady)
    }

    @Test
    fun clearingTheBlockWhileShuffledKeepsTheCursorOnThePlayingTrack() {
        seedShuffledQueue(seed = 7L)
        val currentId =
            controller.state.value.item!!
                .id
        controller.addToQueue(1, QueueKind.Song, "s1")
        await { runBlocking { controller.upcomingItem()?.id } == "s1" }

        controller.clearUpNext()

        await { runBlocking { queues.snapshot().upNext }.isEmpty() }
        val after = runBlocking { queues.snapshot() }
        assertEquals(currentId, runBlocking { queues.itemAt(after, controller.state.value.position!!)?.song?.id })
    }

    @Test
    fun advancingOutOfABlockTrackWhileShuffledPlaysTheNextBlockTrack() {
        seedShuffledQueue(seed = 5L)
        seedSong("x1", "al2")
        seedSong("x2", "al2")
        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.addToQueue(1, QueueKind.Song, "x2")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        controller.playAt(1)
        await {
            controller.state.value.item
                ?.id == "x1"
        }
        controller.next()

        await {
            controller.state.value.item
                ?.id == "x2"
        }
    }

    @Test
    fun movingABlockTrackWhileShuffledReordersTheBlock() {
        seedShuffledQueue(seed = 5L)
        seedSong("x1", "al2")
        seedSong("x2", "al2")
        controller.addToQueue(1, QueueKind.Song, "x1")
        controller.addToQueue(1, QueueKind.Song, "x2")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        runBlocking { controller.move(2, 1) }

        val after = runBlocking { queues.snapshot() }
        assertEquals("x2", runBlocking { queues.itemAt(after, after.anchorPlay + 1)?.song?.id })
        assertEquals("x1", runBlocking { queues.itemAt(after, after.anchorPlay + 2)?.song?.id })
    }

    @Test
    fun undoingARemovalRestoresTheShuffledOrder() {
        seedShuffledQueue(seed = 42L)
        val orderBefore = resolvedIds()
        val currentPosition = controller.state.value.position!!
        val before = runBlocking { queues.snapshot() }
        val removePosition = (0 until before.size).first { it != currentPosition }

        runBlocking { controller.removeAt(removePosition) }
        assertNotEquals(orderBefore, resolvedIds())

        runBlocking { controller.undo() }

        await { controller.state.value.shuffle && resolvedIds() == orderBefore }
        assertEquals(orderBefore, resolvedIds())
        assertEquals(currentPosition, controller.state.value.position)
    }

    @Test
    fun removingANonCurrentTrackWhileShuffledKeepsTheCursorOnThePlayingTrack() {
        seedShuffledQueue(seed = 12345L)
        val currentId =
            controller.state.value.item!!
                .id
        val before = runBlocking { queues.snapshot() }
        val currentPosition = controller.state.value.position!!
        val removePosition = (0 until before.size).first { it != currentPosition }

        runBlocking { controller.removeAt(removePosition) }

        val after = runBlocking { queues.snapshot() }
        assertEquals(
            currentId,
            controller.state.value.item
                ?.id,
        )
        assertEquals(currentId, runBlocking { queues.itemAt(after, controller.state.value.position!!)?.song?.id })
    }

    @Test
    fun removingANonCurrentTrackWhileShuffledKeepsTheBlockNext() {
        seedAlbum(6, sourceId = 1)
        seedSong("x1", "al2")
        runBlocking {
            queues.replace(listOf(queues.albumEntry(1, "al1")))
            queues.setShuffle(999L)
            queues.setCursor(0)
        }
        controller.connect()
        await { controller.state.value.item != null && controller.state.value.shuffle }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }

        val currentId =
            controller.state.value.item!!
                .id
        val before = runBlocking { queues.snapshot() }
        val currentPosition = controller.state.value.position!!
        val removePosition = (0 until before.size).first { !before.isUpNext(it) && it != currentPosition }

        runBlocking { controller.removeAt(removePosition) }

        val after = runBlocking { queues.snapshot() }
        assertEquals(currentId, runBlocking { queues.itemAt(after, controller.state.value.position!!)?.song?.id })
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
    }

    @Test
    fun movingContextTracksWhileShuffledIsIgnored() {
        seedAlbum(6, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        controller.toggleShuffle()
        await { controller.state.value.shuffle }
        val currentId =
            controller.state.value.item!!
                .id
        val before =
            runBlocking {
                val snap = queues.snapshot()
                (0 until snap.size).mapNotNull { queues.itemAt(snap, it)?.song?.id }
            }
        val position = controller.state.value.position!!
        val from = (position + 1) % 6
        val to = (position + 3) % 6

        runBlocking { controller.move(from, to) }

        val after =
            runBlocking {
                val snap = queues.snapshot()
                (0 until snap.size).mapNotNull { queues.itemAt(snap, it)?.song?.id }
            }
        assertEquals(before, after)
        assertEquals(
            currentId,
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun nextWrapsToTheStartWhenRepeating() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        controller.cycleRepeat()
        assertEquals(RepeatMode.All, controller.state.value.repeat)

        controller.next()
        await {
            controller.state.value.item
                ?.id == "s1"
        }
    }

    @Test
    fun nextOnTheLastTrackDoesNothingWithoutRepeat() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        controller.next()
        Thread.sleep(100)

        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun previousRestartsTheTrackWhenPastTheThreshold() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        handle.positionMs = 5_000L
        controller.previous()

        await { handle.operations.contains("seekTo(0)") }
        assertEquals(
            "s2",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun previousFromTheStartRestartsWithoutRepeat() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.previous()

        assertTrue(handle.operations.contains("seekTo(0)"))
        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun previousFromTheStartWrapsWithRepeatAll() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.cycleRepeat()
        controller.previous()
        await {
            controller.state.value.item
                ?.id == "s3"
        }
    }

    @Test
    fun repeatAllRestartsTheQueueWhenItEnds() {
        seedAlbum(3, sourceId = 1)

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }

        controller.cycleRepeat()
        assertEquals(RepeatMode.All, controller.state.value.repeat)

        handle.finish()
        handle.emitEvents()
        await {
            controller.state.value.item
                ?.id == "s1"
        }
    }

    @Test
    fun tappingASongWhileShuffledPlaysThatSong() {
        seedAlbum(5, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.toggleShuffle()
        await { controller.state.value.shuffle }

        controller.playAlbum(1, "al1", 3)
        await {
            controller.state.value.item
                ?.id == "s4"
        }

        assertEquals("s4", handle.currentItem?.id)
        val shuffled = runBlocking { queues.snapshot() }
        assertEquals("s4", runBlocking { queues.itemAt(shuffled, controller.state.value.position!!)?.song?.id })
    }

    @Test
    fun jumpingInTheQueueWhileShuffledKeepsTheOrder() {
        seedAlbum(5, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        controller.toggleShuffle()
        await { controller.state.value.shuffle }
        val order = handle.items.map { it.id }

        controller.playAt(2)
        await { controller.state.value.position == 2L }

        assertEquals(order, handle.items.map { it.id })
        assertEquals(
            order[2],
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun repeatAllLoopsASingleTrackQueue() {
        seedAlbum(1, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1" && controller.state.value.isPlaying
        }

        controller.cycleRepeat()
        assertEquals(RepeatMode.All, controller.state.value.repeat)

        handle.finish()
        handle.emitEvents()
        await { controller.state.value.isPlaying }

        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun aSingleTrackQueueHasNoAdjacentArtwork() {
        seedAlbum(1, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.cycleRepeat()
        assertEquals(RepeatMode.All, controller.state.value.repeat)

        assertNull(runBlocking { controller.upcomingItem() })
        assertNull(runBlocking { controller.previousItem() })
    }

    @Test
    fun aSingleDownloadedTrackHasNoAdjacentArtworkWhenOffline() {
        seedAlbum(1, sourceId = 1)
        markDownloaded(1, "s1")
        setOffline()
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        controller.cycleRepeat()
        assertEquals(RepeatMode.All, controller.state.value.repeat)

        assertNull(runBlocking { controller.upcomingItem() })
        assertNull(runBlocking { controller.previousItem() })
    }

    @Test
    fun repeatAllLoopsAfterEndingWithRepeatOff() {
        seedAlbum(2, sourceId = 1)

        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.isPlaying }

        handle.finish()
        handle.emitEvents()
        await { !controller.state.value.isPlaying }

        controller.togglePlayPause()
        await { controller.state.value.isPlaying }
        controller.cycleRepeat()
        assertEquals(RepeatMode.All, controller.state.value.repeat)

        handle.finish()
        handle.emitEvents()
        await { controller.state.value.isPlaying }
    }

    @Test
    fun shufflePlayStartsShuffledOnARandomTrack() {
        seedAlbum(5, sourceId = 1)

        controller.shuffleAlbum(1, "al1")
        await { controller.state.value.item != null && controller.state.value.shuffle }

        assertTrue(controller.state.value.shuffle)
        assertTrue(
            controller.state.value.item!!
                .id in listOf("s1", "s2", "s3", "s4", "s5"),
        )
        assertEquals(
            controller.state.value.item!!
                .id,
            handle.currentItem?.id,
        )
    }

    @Test
    fun shufflePlayStartsAtTheTopOfTheQueue() {
        seedAlbum(20, sourceId = 1)

        controller.shuffleAlbum(1, "al1")
        await { controller.state.value.item != null && controller.state.value.shuffle }

        assertEquals(0L, controller.state.value.position)
        val snapshot = runBlocking { queues.snapshot() }
        assertEquals(
            controller.state.value.item
                ?.id,
            runBlocking { queues.itemAt(snapshot, 0)?.song?.id },
        )
    }

    @Test
    fun enablingShufflePinsThePlayingTrackToTheTop() {
        seedAlbum(20, sourceId = 1)

        controller.playAlbum(1, "al1", 7)
        await {
            controller.state.value.item
                ?.id == "s8"
        }

        controller.toggleShuffle()
        await { controller.state.value.shuffle }

        assertEquals(0L, controller.state.value.position)
        assertEquals(
            "s8",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun removingAContextTrackWhileShuffledKeepsThePlayingTrackAndTheBlock() {
        seedAlbum(6, sourceId = 1)
        seedSong("x1", "al2")

        controller.playAlbum(1, "al1", 2)
        await {
            controller.state.value.item
                ?.id == "s3"
        }
        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
        controller.toggleShuffle()
        await { controller.state.value.shuffle && runBlocking { controller.upcomingItem()?.id } == "x1" }

        val currentId =
            controller.state.value.item!!
                .id
        val before = runBlocking { queues.snapshot() }
        val currentPosition = controller.state.value.position!!
        val removePosition = (0 until before.size).first { !before.isUpNext(it) && it != currentPosition }

        runBlocking { controller.removeAt(removePosition) }

        await {
            val snap = runBlocking { queues.snapshot() }
            controller.state.value.item
                ?.id == currentId &&
                runBlocking { queues.itemAt(snap, controller.state.value.position!!)?.song?.id } == currentId
        }
        await { runBlocking { controller.upcomingItem()?.id } == "x1" }
    }

    @Test
    fun shufflingTheSameAlbumAgainPicksADifferentTrack() {
        seedAlbum(5, sourceId = 1)

        controller.shuffleAlbum(1, "al1")
        await { controller.state.value.item != null }
        val first =
            controller.state.value.item
                ?.id

        controller.shuffleAlbum(1, "al1")
        await {
            controller.state.value.item
                ?.id != first
        }

        assertTrue(
            controller.state.value.item
                ?.id != first,
        )
    }

    @Test
    fun playInOrderTurnsOffShuffle() {
        seedAlbum(3, sourceId = 1)

        controller.shuffleAlbum(1, "al1")
        await { controller.state.value.shuffle }

        controller.playAlbumInOrder(1, "al1")
        await { !controller.state.value.shuffle }

        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(0L, controller.state.value.position)
    }

    @Test
    fun shufflePlayOnASingleTrackAlbumPlaysIt() {
        seedAlbum(1, sourceId = 1)

        controller.shuffleAlbum(1, "al1")
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        assertTrue(controller.state.value.shuffle)
    }

    @Test
    fun shuffleArtistPlaysAcrossAllOfTheArtistsAlbums() {
        seedArtist()

        controller.shuffleArtist(1, "ar1")
        await { controller.state.value.item != null && controller.state.value.shuffle }

        assertTrue(controller.state.value.shuffle)
        assertEquals(
            QueueKind.Artist,
            controller.state.value.context
                ?.kind,
        )
        assertEquals(
            "ar1",
            controller.state.value.context
                ?.refId,
        )
        assertEquals("Artist", runBlocking { controller.sourceTitle(controller.state.value.context, resources) })
        assertEquals(setOf("a1", "a2", "a3", "b1", "b2"), handle.items.map { it.id }.toSet())
    }

    @Test
    fun aColdDiscographyShelfRetainsItsArtistTitleThroughUndo() {
        seedArtist()
        controller.playAlbums(1, listOf("al2", "al1"), shuffled = false, artistId = "ar1")
        await {
            controller.state.value.item
                ?.id == "b1"
        }
        assertEquals("Artist", runBlocking { controller.sourceTitle(null, resources) })
        runBlocking {
            assertTrue(controller.clearUpcoming())
            controller.undo()
        }
        assertEquals("Artist", runBlocking { controller.sourceTitle(null, resources) })
    }

    @Test
    fun aConnectedShuffledShelfKeepsItsArtistTitleAcrossAlbums() {
        seedArtist()
        controller.playAlbum(1, "al1", 0)
        await { controller.state.value.item != null }
        controller.playAlbums(1, listOf("al2", "al1"), shuffled = true, artistId = "ar1")
        await { controller.state.value.shuffle }
        assertEquals("Artist", runBlocking { controller.sourceTitle(null, resources) })
        assertEquals(setOf("a1", "a2", "a3", "b1", "b2"), handle.items.map { it.id }.toSet())
        assertTrue(handle.items.all { it.albumContext })
        controller.playAt(4)
        await { controller.state.value.position == 4L }
        assertEquals("Artist", runBlocking { controller.sourceTitle(controller.state.value.context, resources) })
    }

    @Test
    fun aDiscographyShelfPlaysItsAlbumsInTheListedOrderAsAlbumReferences() {
        seedArtist()
        controller.shuffleAlbum(1, "al1")
        await { controller.state.value.shuffle }

        controller.playAlbums(1, listOf("al2", "al1"), shuffled = false, artistId = "ar1")
        await {
            !controller.state.value.shuffle && controller.state.value.item
                ?.id == "b1"
        }

        assertEquals(listOf("b1", "b2", "a1", "a2", "a3"), handle.items.map { it.id })
        assertEquals(
            QueueKind.Album,
            controller.state.value.context
                ?.kind,
        )
        assertEquals(
            "al2",
            controller.state.value.context
                ?.refId,
        )
        assertEquals(listOf("al2", "al1"), runBlocking { db.queueDao().entries().map { it.refId } })
        assertEquals("Artist", runBlocking { controller.sourceTitle(null, resources) })
    }

    @Test
    fun shufflingADiscographyShelfShufflesAcrossItsAlbumsOnly() {
        seedArtist()

        controller.playAlbums(1, listOf("al2"), shuffled = true, artistId = "ar1")
        await { controller.state.value.shuffle && controller.state.value.item != null }

        assertEquals(setOf("b1", "b2"), handle.items.map { it.id }.toSet())
        assertEquals("Artist", runBlocking { controller.sourceTitle(null, resources) })
    }

    @Test
    fun shuffleGenrePlaysOnlyThatGenresSongs() {
        seedGenre()

        controller.shuffleGenre(1, "Rock")
        await { controller.state.value.item != null && controller.state.value.shuffle }

        assertTrue(controller.state.value.shuffle)
        assertEquals(
            QueueKind.Genre,
            controller.state.value.context
                ?.kind,
        )
        assertEquals(
            "Rock",
            controller.state.value.context
                ?.refId,
        )
        assertEquals(setOf("r1", "r2"), handle.items.map { it.id }.toSet())
    }

    @Test
    fun shuffleStarredPlaysOnlyStarredSongs() {
        seedStarred()

        controller.shuffleStarred(1)
        await { controller.state.value.item != null && controller.state.value.shuffle }

        assertTrue(controller.state.value.shuffle)
        assertEquals(
            QueueKind.Starred,
            controller.state.value.context
                ?.kind,
        )
        assertEquals(setOf("t1", "t2"), handle.items.map { it.id }.toSet())
    }

    @Test
    fun shuffleDownloadedPlaysOnlyDownloadedSongs() {
        seedAlbum(3, sourceId = 1)
        markDownloaded(1, "s1")
        markDownloaded(1, "s3")

        controller.shuffleDownloaded(1)
        await { controller.state.value.item != null && controller.state.value.shuffle }

        assertTrue(controller.state.value.shuffle)
        assertEquals(
            QueueKind.Downloaded,
            controller.state.value.context
                ?.kind,
        )
        assertEquals(setOf("s1", "s3"), handle.items.map { it.id }.toSet())
    }

    @Test
    fun artistQueueRowsFollowTheFlatShuffleIdOrder() {
        seedArtist()
        runBlocking { queues.replace(listOf(queues.artistEntry(1, "ar1"))) }

        val snapshot = runBlocking { queues.snapshot() }
        val paged = (0 until snapshot.size).map { runBlocking { queues.itemAt(snapshot, it)?.song?.id } }
        val flat = runBlocking { db.queueDao().artistSongIds(1, "ar1") }

        assertEquals(listOf("b1", "b2", "a1", "a2", "a3"), flat)
        assertEquals(flat, paged)
    }

    @Test
    fun restoringAfterTheSavedSongWasDeletedStartsTheNextTrackFromItsBeginning() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        runBlocking {
            queues.setPosition(12_000L, "s2")
            // A sync removed the song that was playing.
            db.libraryDao().deleteSongs(1, listOf("s2"))
        }

        val restoredHandle = FakePlayerHandle()
        val restored = controllerOn(dispatcher, restoredHandle)
        restored.connect()
        await {
            restored.state.value.item
                ?.id == "s3"
        }

        assertEquals(0L, restored.positionMs.value)
        assertEquals(
            "setWindow(size=2, start=1, position=0)",
            restoredHandle.operations.first { it.startsWith("setWindow") },
        )
        assertEquals(0L, runBlocking { queues.cursorPositionMs() })
    }

    @Test
    fun restoringFollowsTheSavedSongWhenATrackWasAddedBeforeIt() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        runBlocking {
            queues.setPosition(12_000L, "s2")
            // A sync added an earlier track, so the saved cursor now points at the song before s2.
            db.libraryDao().upsertSongs(
                listOf(
                    Song(
                        sourceId = 1,
                        id = "s0",
                        albumId = "al1",
                        artistId = "ar1",
                        title = "Song 0",
                        album = "Album",
                        artist = "Artist",
                        duration = 100,
                        track = 0,
                        disc = 1,
                        starred = null,
                        genre = null,
                    ),
                ),
            )
        }

        val restoredHandle = FakePlayerHandle()
        val restored = controllerOn(dispatcher, restoredHandle)
        restored.connect()
        await { restored.state.value.item != null }

        assertEquals(
            "s2",
            restored.state.value.item
                ?.id,
        )
        assertEquals(12_000L, restored.positionMs.value)
        assertEquals(2L, runBlocking { queues.cursor() })
    }

    @Test
    fun restoringResumesFromTheSavedPosition() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        runBlocking { queues.setPosition(12_000L) }

        val restoredHandle = FakePlayerHandle()
        val restored = controllerOn(dispatcher, restoredHandle)
        restored.connect()
        await {
            restored.state.value.item
                ?.id == "s1"
        }

        assertEquals(12_000L, restored.positionMs.value)
        assertEquals(100_000L, restored.state.value.durationMs)
        assertEquals(
            "setWindow(size=3, start=0, position=12000)",
            restoredHandle.operations.first { it.startsWith("setWindow") },
        )
    }

    @Test
    fun changingTrackResetsTheSavedPosition() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        runBlocking { queues.setPosition(60_000L) }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "s2"
        }

        assertEquals(0L, runBlocking { queues.cursorPositionMs() })
    }

    @Test
    fun refreshingMediaItemsLeavesAnUnaffectedQueueAlone() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { handle.operations.contains("play") }
        handle.positionMs = 42_000L
        val windows = handle.operations.count { it.startsWith("setWindow") }

        controller.refreshMediaItems()
        Thread.sleep(200)

        assertEquals(windows, handle.operations.count { it.startsWith("setWindow") })
        assertEquals("s1", handle.currentItem?.id)
        assertEquals(42_000L, handle.positionMs)
    }

    @Test
    fun refreshingMediaItemsReplacesOnlyAnItemWhoseLocalFileIsGone() {
        seedAlbum(3, sourceId = 1)
        controller.playAlbum(1, "al1", 0)
        await { handle.operations.contains("play") }
        val windows = handle.operations.count { it.startsWith("setWindow") }
        handle.uris = handle.items.mapIndexed { index, item -> if (index == 0) "file:///gone" else "http://stream/${item.id}" }

        controller.refreshMediaItems()

        await { handle.operations.any { it.startsWith("replaceItem(0,") } }
        assertEquals(windows, handle.operations.count { it.startsWith("setWindow") })
        assertEquals(0, handle.operations.count { it.startsWith("replaceItem(1,") })
    }

    @Test
    fun positionTickerAdvancesPositionWithoutEmittingPlaybackState() =
        runBlocking {
            seedAlbum(3, sourceId = 1)
            controller.playAlbum(1, "al1", 0)
            await { controller.state.value.isPlaying }

            val emissions = CopyOnWriteArrayList<PlaybackState>()
            val collector = launch(Dispatchers.Default) { controller.state.collect { emissions += it } }
            await { emissions.isNotEmpty() }
            val baseline = emissions.size

            handle.positionMs = 7_000L
            delay(1_200L)

            assertEquals(7_000L, controller.positionMs.value)
            assertEquals(baseline, emissions.size)
            collector.cancel()
        }

    @Test
    fun positionTickerStopsWhenPaused() =
        runBlocking {
            seedAlbum(3, sourceId = 1)
            controller.playAlbum(1, "al1", 0)
            await { controller.state.value.isPlaying }

            handle.positionMs = 7_000L
            delay(700L)
            controller.togglePlayPause()
            await { !controller.state.value.isPlaying }
            val paused = controller.positionMs.value

            handle.positionMs = 9_000L
            delay(700L)

            assertEquals(paused, controller.positionMs.value)
        }

    @Test
    fun changingStreamQualityReloadsTheCurrentItemAtTheSamePosition() {
        seedAlbum(60, sourceId = 1)
        runBlocking { prefs.setStreamQuality(NetworkMode.Wifi, StreamQuality(64, null)) }
        await { sources.quality.value == StreamQuality(64, null) }

        controller.playAlbum(1, "al1", 10)
        await { handle.operations.contains("play") }
        handle.positionMs = 42_000L
        val windows = handle.operations.count { it.startsWith("setWindow") }

        runBlocking { prefs.setStreamQuality(NetworkMode.Wifi, StreamQuality(128, "opus")) }
        await { handle.operations.count { it.startsWith("setWindow") } > windows }

        assertEquals("s11", handle.currentItem?.id)
        assertEquals(42_000L, handle.positionMs)
        assertEquals(listOf("prepare", "play"), handle.operations.takeLast(2))
    }

    @Test
    fun changingStreamQualityWhilePausedReloadsWithoutResuming() {
        seedAlbum(60, sourceId = 1)
        runBlocking { prefs.setStreamQuality(NetworkMode.Wifi, StreamQuality(64, null)) }
        await { sources.quality.value == StreamQuality(64, null) }

        controller.playAlbum(1, "al1", 10)
        await { handle.playWhenReady }
        controller.togglePlayPause()
        await { !handle.playWhenReady }
        handle.positionMs = 33_000L
        val before = handle.operations.size
        val windows = handle.operations.count { it.startsWith("setWindow") }

        runBlocking { prefs.setStreamQuality(NetworkMode.Wifi, StreamQuality(128, "opus")) }
        await { handle.operations.count { it.startsWith("setWindow") } > windows }

        assertEquals(33_000L, handle.positionMs)
        assertFalse(handle.playWhenReady)
        assertTrue(handle.operations.drop(before).none { it.startsWith("prepare") || it.startsWith("play") })
    }

    @Test
    fun switchingToTheOtherModeReloadsWithItsQuality() {
        seedAlbum(60, sourceId = 1)
        runBlocking {
            prefs.setStreamQuality(NetworkMode.Wifi, StreamQuality(320, null))
            prefs.setStreamQuality(NetworkMode.Mobile, StreamQuality(96, "opus"))
        }
        await { sources.quality.value == StreamQuality(320, null) }

        controller.playAlbum(1, "al1", 10)
        await { handle.operations.contains("play") }
        handle.positionMs = 12_000L
        val windows = handle.operations.count { it.startsWith("setWindow") }

        networkMode.value = NetworkMode.Mobile
        await { sources.quality.value == StreamQuality(96, "opus") }
        await { handle.operations.count { it.startsWith("setWindow") } > windows }

        assertEquals("s11", handle.currentItem?.id)
        assertEquals(12_000L, handle.positionMs)
    }

    @Test
    fun switchingToTheOtherModeWithEqualQualityDoesNotReload() {
        seedAlbum(60, sourceId = 1)
        runBlocking {
            prefs.setStreamQuality(NetworkMode.Wifi, StreamQuality(96, "opus"))
            prefs.setStreamQuality(NetworkMode.Mobile, StreamQuality(96, "opus"))
        }
        await { sources.quality.value == StreamQuality(96, "opus") }

        controller.playAlbum(1, "al1", 10)
        await { handle.operations.contains("play") }
        val windows = handle.operations.count { it.startsWith("setWindow") }

        networkMode.value = NetworkMode.Mobile
        runBlocking { delay(300) }

        assertEquals(windows, handle.operations.count { it.startsWith("setWindow") })
    }

    @Test
    fun togglingOnlineKeepsTheCurrentDownloadedTrack() {
        seedAlbum(5, sourceId = 1)
        markDownloaded(1, "s1")
        markDownloaded(1, "s3")
        markDownloaded(1, "s5")

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        setOffline()
        await { handle.items.map { it.id } == listOf("s1", "s3", "s5") }

        handle.advanceTo(2)
        await {
            controller.state.value.item
                ?.id == "s5"
        }
        assertEquals(
            "s5",
            controller.state.value.item
                ?.id,
        )

        handle.operations.clear()
        setOnline()

        await { handle.operations.any { it.startsWith("add") } }
        assertFalse(handle.operations.any { it.startsWith("setWindow") })
        assertFalse(handle.operations.any { it == "prepare" || it == "play" || it == "pause" })
        assertEquals(
            "s5",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun offlineRemovingThePlayingTrackPlaysTheNextDownloaded() {
        seedAlbum(4, sourceId = 1)
        markDownloaded(1, "s1")
        markDownloaded(1, "s3")
        setOffline()
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        runBlocking { controller.removeAt(0) }

        await {
            controller.state.value.item
                ?.id == "s3"
        }
        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
        assertEquals(1L, controller.state.value.position)
    }

    @Test
    fun offlineDeletingADownloadDropsItFromTheWindow() {
        seedAlbum(3, sourceId = 1)
        markDownloaded(1, "s1")
        markDownloaded(1, "s2")
        markDownloaded(1, "s3")
        setOffline()
        controller.playAlbum(1, "al1", 0)
        await { handle.items.map { it.id } == listOf("s1", "s2", "s3") }

        runBlocking { downloads.remove(1, "s2") }
        controller.refreshMediaItems()

        await { handle.items.none { it.id == "s2" } }
        assertEquals(listOf("s1", "s3"), handle.items.map { it.id })
    }

    @Test
    fun offlinePreviousSkipsToThePreviousDownloaded() {
        seedAlbum(5, sourceId = 1)
        markDownloaded(1, "s1")
        markDownloaded(1, "s4")
        setOffline()
        controller.playAlbum(1, "al1", 3)
        await {
            controller.state.value.item
                ?.id == "s4"
        }

        controller.previous()

        await {
            controller.state.value.item
                ?.id == "s1"
        }
        assertEquals(
            "s1",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun offlinePlayStartsAtTheNearestDownloadedWhenTheTargetIsNotDownloaded() {
        seedAlbum(60, sourceId = 1)
        markDownloaded(1, "s50")
        setOffline()

        controller.playAlbum(1, "al1", 0)

        await {
            controller.state.value.item
                ?.id == "s50"
        }
        assertTrue(handle.items.isNotEmpty())
    }

    @Test
    fun offlineShuffleStartsOnADownloadedTrack() {
        seedAlbum(60, sourceId = 1)
        markDownloaded(1, "s50")
        markDownloaded(1, "s60")
        setOffline()

        controller.shuffleAlbum(1, "al1")

        await {
            controller.state.value.item
                ?.id in listOf("s50", "s60")
        }
        assertTrue(handle.items.isNotEmpty())
    }

    @Test
    fun offlineShuffleArtistPlaysOnlyDownloadedTracks() {
        seedArtist()
        markDownloaded(1, "a1")
        markDownloaded(1, "b2")
        setOffline()

        controller.shuffleArtist(1, "ar1")

        await {
            controller.state.value.item
                ?.id in listOf("a1", "b2")
        }
        assertEquals(setOf("a1", "b2"), handle.items.map { it.id }.toSet())
        assertEquals(
            QueueKind.Artist,
            controller.state.value.context
                ?.kind,
        )
    }

    @Test
    fun offlinePlayAlbumFiltersTheWindowToDownloadedSongs() {
        seedAlbum(4, sourceId = 1)
        markDownloaded(1, "s1")
        markDownloaded(1, "s3")
        setOffline()

        controller.playAlbum(1, "al1", 0)

        await { handle.items.map { it.id } == listOf("s1", "s3") }
        assertEquals(listOf("s1", "s3"), handle.items.map { it.id })
        assertEquals(listOf(QueueKind.Album), runBlocking { queues.snapshot().entries }.map { it.entry.kind })
        assertEquals(1, runBlocking { queues.snapshot().entries }.size)
    }

    @Test
    fun offlinePlaylistPlayKeepsASingleReferenceQueue() {
        seedAlbum(3, sourceId = 1)
        runBlocking {
            db.libraryDao().upsertPlaylists(
                listOf(Playlist(1, "pl1", "Playlist", comment = null, coverArt = null, songCount = 3, created = 0)),
            )
            db.libraryDao().upsertPlaylistSongs(
                listOf(
                    PlaylistSong(1, "pl1", "s1", 0),
                    PlaylistSong(1, "pl1", "s2", 1),
                    PlaylistSong(1, "pl1", "s3", 2),
                ),
            )
        }
        markDownloaded(1, "s1")
        markDownloaded(1, "s2")
        markDownloaded(1, "s3")
        setOffline()

        controller.playPlaylist(1, "pl1", 0)

        await { handle.items.map { it.id } == listOf("s1", "s2", "s3") }
        assertEquals(listOf(QueueKind.Playlist), runBlocking { queues.snapshot().entries }.map { it.entry.kind })
        assertEquals(1, runBlocking { queues.snapshot().entries }.size)
    }

    @Test
    fun offlinePlayAlbumStartsAtTheOrdinalItIsGiven() {
        seedAlbum(4, sourceId = 1)
        markDownloaded(1, "s2")
        markDownloaded(1, "s3")
        setOffline()

        controller.playAlbum(1, "al1", 2)

        await {
            controller.state.value.item
                ?.id == "s3"
        }
        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun offlinePlayAlbumKeepsTheAlbumAsThePlayingContext() {
        seedAlbum(4, sourceId = 1)
        markDownloaded(1, "s1")
        markDownloaded(1, "s3")
        setOffline()

        controller.playAlbum(1, "al1", 0)

        await {
            controller.state.value.context
                ?.kind == QueueKind.Album
        }
        assertEquals(
            QueueKind.Album,
            controller.state.value.context
                ?.kind,
        )
        assertEquals(
            "al1",
            controller.state.value.context
                ?.refId,
        )
    }

    @Test
    fun offlineUpNextPlaysAndIsConsumed() {
        seedAlbum(8, sourceId = 1)
        seedSong("x1", "al2")
        (1..8).filter { it != 2 }.forEach { markDownloaded(1, "s$it") }
        markDownloaded(1, "x1")

        controller.playAlbum(1, "al1", 3)
        await {
            controller.state.value.item
                ?.id == "s4"
        }

        setOffline()
        await { handle.items.map { it.id } == listOf("s1", "s3", "s4", "s5", "s6", "s7", "s8") }

        controller.addToQueue(1, QueueKind.Song, "x1")
        await { runBlocking { queues.snapshot().upNextSize } == 1L }

        controller.next()
        await {
            controller.state.value.item
                ?.id == "x1"
        }

        controller.next()
        await { runBlocking { queues.snapshot().upNextSize } == 0L }
        await {
            controller.state.value.item
                ?.id == "s5"
        }
        assertEquals(
            "s5",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun togglingOfflineKeepsADownloadedCurrentTrack() {
        seedAlbum(4, sourceId = 1)
        (1..4).forEach { markDownloaded(1, "s$it") }
        controller.playAlbum(1, "al1", 1)
        await {
            controller.state.value.item
                ?.id == "s2"
        }
        handle.operations.clear()

        setOffline()

        await { handle.operations.any { it.startsWith("remove") || it.startsWith("add") } }
        assertFalse(handle.operations.any { it.startsWith("setWindow") })
        assertFalse(handle.operations.any { it == "prepare" || it == "play" || it == "pause" })
        assertEquals(
            "s2",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun togglingOfflineSkipsANonDownloadedCurrentTrack() {
        seedAlbum(4, sourceId = 1)
        markDownloaded(1, "s3")
        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }

        setOffline()

        await {
            controller.state.value.item
                ?.id == "s3"
        }
        assertEquals(
            "s3",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun offlineNextCrossesTheLoadedWindowBoundary() {
        seedAlbum(30, sourceId = 1)
        (1..30).forEach { markDownloaded(1, "s$it") }
        setOffline()

        controller.playAlbum(1, "al1", 0)
        await {
            controller.state.value.item
                ?.id == "s1"
        }
        assertTrue("expected a bounded window, was ${handle.itemCount}", handle.itemCount < 30)

        handle.advanceTo(handle.itemCount - 1)
        await {
            controller.state.value.item
                ?.id == "s26"
        }

        controller.next()

        await {
            controller.state.value.item
                ?.id == "s27"
        }
        assertEquals(
            "s27",
            controller.state.value.item
                ?.id,
        )
    }

    @Test
    fun offlineEndedPlaybackAdvancesPastTheLoadedWindow() {
        seedAlbum(30, sourceId = 1)
        (1..30).forEach { markDownloaded(1, "s$it") }
        setOffline()

        controller.playAlbum(1, "al1", 0)
        await {
            handle.playWhenReady && controller.state.value.item
                ?.id == "s1"
        }
        runBlocking { withContext(dispatcher) { handle.advanceTo(handle.itemCount - 1) } }
        await {
            controller.state.value.item
                ?.id == "s26"
        }

        runBlocking { withContext(dispatcher) { handle.finish() } }

        await {
            controller.state.value.item
                ?.id == "s27"
        }
        assertEquals(
            "s27",
            controller.state.value.item
                ?.id,
        )
    }

    private fun markDownloaded(
        sourceId: Long,
        songId: String,
    ) {
        val file = File(downloadsDir, "$sourceId/$songId")
        val deadline = System.nanoTime() + TEST_TIMEOUT_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            runBlocking {
                db.downloadDao().upsert(SongDownload(sourceId, songId, DownloadStatus.Completed))
                file.parentFile?.mkdirs()
                file.writeBytes(byteArrayOf(1))
                downloads.reconcile()
            }
            if (downloads.localUri(songId) != null) return
            Thread.sleep(10)
        }
        assertTrue("Timed out marking $songId downloaded", downloads.localUri(songId) != null)
    }

    private fun setOffline() {
        sources.setOfflineMode(true)
        runBlocking { withTimeout(TEST_TIMEOUT_MS) { sources.offline.first { it } } }
    }

    private fun setOnline() {
        sources.setOfflineMode(false)
        runBlocking { withTimeout(TEST_TIMEOUT_MS) { sources.offline.first { !it } } }
    }

    private fun seedAlbum(
        count: Int,
        sourceId: Long,
    ) {
        runBlocking {
            db.sourcesDao().upsertSource(
                Source(sourceId, "source $sourceId", "http://localhost:$sourceId", sourceId == 1L, sourceId),
            )
            db.libraryDao().upsertSongs(
                (1..count).map { track ->
                    Song(
                        sourceId = sourceId,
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

    private fun seedArtist() {
        runBlocking {
            db.sourcesDao().upsertSource(Source(1, "source 1", "http://localhost:1", true, 1))
            db.libraryDao().upsertArtists(listOf(Artist(sourceId = 1, id = "ar1", name = "Artist", albumCount = 2, starred = null)))
            db.libraryDao().upsertAlbums(
                listOf(
                    Album(
                        sourceId = 1,
                        id = "al1",
                        artistId = "ar1",
                        name = "First",
                        albumArtist = "Artist",
                        created = 0,
                        coverArt = null,
                        genre = null,
                        year = 2001,
                        starred = null,
                        songCount = 3,
                    ),
                    Album(
                        sourceId = 1,
                        id = "al2",
                        artistId = "ar1",
                        name = "Second",
                        albumArtist = "Artist",
                        created = 0,
                        coverArt = null,
                        genre = null,
                        year = 2002,
                        starred = null,
                        songCount = 2,
                    ),
                ),
            )
            db.libraryDao().upsertSongs(
                listOf(
                    Song(1, "a1", "al1", "ar1", "A1", "First", "Artist", 100, 1, 1, null, null),
                    Song(1, "a2", "al1", "ar1", "A2", "First", "Artist", 100, 2, 1, null, null),
                    Song(1, "a3", "al1", "ar1", "A3", "First", "Artist", 100, 3, 1, null, null),
                    Song(1, "b1", "al2", "ar1", "B1", "Second", "Artist", 100, 1, 1, null, null),
                    Song(1, "b2", "al2", "ar1", "B2", "Second", "Artist", 100, 2, 1, null, null),
                ),
            )
        }
    }

    private fun seedGenre() {
        runBlocking {
            db.sourcesDao().upsertSource(Source(1, "source 1", "http://localhost:1", true, 1))
            db.libraryDao().upsertSongs(
                listOf(
                    Song(1, "r1", "al1", "ar1", "Rock 1", "Album", "Artist", 100, 1, 1, null, null),
                    Song(1, "r2", "al1", "ar1", "Rock 2", "Album", "Artist", 100, 2, 1, null, null),
                    Song(1, "j1", "al1", "ar1", "Jazz 1", "Album", "Artist", 100, 3, 1, null, null),
                ),
            )
            db.useWriterConnection { connection ->
                listOf("r1" to "Rock", "r2" to "Rock", "j1" to "Jazz").forEach { (songId, genre) ->
                    connection.usePrepared(
                        "INSERT INTO library_song_genres (sourceId, songId, position, genre) VALUES (1, '$songId', 0, '$genre')",
                    ) { it.step() }
                }
            }
        }
    }

    private fun seedStarred() {
        runBlocking {
            db.sourcesDao().upsertSource(Source(1, "source 1", "http://localhost:1", true, 1))
            db.libraryDao().upsertSongs(
                listOf(
                    Song(1, "t1", "al1", "ar1", "Star 1", "Album", "Artist", 100, 1, 1, 1_700_000_000L, null),
                    Song(1, "t2", "al1", "ar1", "Star 2", "Album", "Artist", 100, 2, 1, 1_700_000_000L, null),
                    Song(1, "n1", "al1", "ar1", "Plain 1", "Album", "Artist", 100, 3, 1, null, null),
                ),
            )
        }
    }

    private fun seedAlbumTracks(
        albumId: String,
        count: Int,
    ) {
        runBlocking {
            db.libraryDao().upsertSongs(
                (1..count).map { track ->
                    Song(
                        sourceId = 1,
                        id = "$albumId-b$track",
                        albumId = albumId,
                        artistId = "ar1",
                        title = "Album $albumId track $track",
                        album = "Album $albumId",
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

    private fun seedSong(
        id: String,
        albumId: String,
    ) {
        runBlocking {
            db.libraryDao().upsertSongs(
                listOf(
                    Song(
                        sourceId = 1,
                        id = id,
                        albumId = albumId,
                        artistId = "ar1",
                        title = "Song $id",
                        album = "Other Album",
                        artist = "Artist",
                        duration = 100,
                        track = 1,
                        disc = 1,
                        starred = null,
                        genre = null,
                    ),
                ),
            )
        }
    }

    // Loads a shuffled album under a fixed seed, so the permutation is deterministic and a test can
    // assert exact positions rather than looping until a lucky seed exposes a bug.
    private fun seedShuffledQueue(
        seed: Long,
        count: Int = 6,
    ) {
        seedAlbum(count, sourceId = 1)
        runBlocking {
            queues.replace(listOf(queues.albumEntry(1, "al1")))
            queues.setShuffle(seed)
            queues.setCursor(0)
        }
        controller.connect()
        await { controller.state.value.item != null && controller.state.value.shuffle }
    }

    private fun resolvedIds(): List<String> =
        runBlocking {
            val snapshot = queues.snapshot()
            (0 until snapshot.size).mapNotNull { queues.itemAt(snapshot, it)?.song?.id }
        }

    private fun controllerOn(
        dispatcher: CoroutineDispatcher,
        handle: FakePlayerHandle,
    ): PlaybackController {
        val scope = CoroutineScope(SupervisorJob() + dispatcher).also { extraScopes += it }
        return PlaybackController(sources, queues, FakePlayerConnection(handle), downloads, scope = scope)
    }

    private fun await(predicate: () -> Boolean) = awaitUntil("waiting for the expected playback state", predicate)
}
