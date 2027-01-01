package com.subtracks.data.musicassistant

import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import com.subtracks.data.model.AlbumSongItem
import com.subtracks.data.model.PlayEvent
import com.subtracks.data.model.Song
import com.subtracks.data.prefs.MusicAssistantSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CastSessionTest {
    @Test
    fun connectsOnlyForTheConfiguredSourceWhileVisibleOrTargetingASpeaker() =
        runTest {
            val f = Fixture(this)
            f.settings.value = f.settings.value.copy(enabled = false)
            f.session.setForeground(true)
            runCurrent()
            assertEquals(CastConnectionState.Off, f.session.connection.value)
            assertEquals(0, f.connects)

            f.source.value = 2
            f.settings.value = f.settings.value.copy(enabled = true)
            runCurrent()
            assertEquals(0, f.connects)
            f.source.value = 1
            f.settings.value = f.settings.value.copy(url = "")
            runCurrent()
            assertEquals(0, f.connects)
            f.settings.value = f.settings.value.copy(url = URL)
            runCurrent()
            assertEquals(CastConnectionState.Connecting, f.session.connection.value)
            tick(10)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)

            f.session.setSpeakerTarget("speaker")
            f.session.setForeground(false)
            runCurrent()
            assertEquals(1, f.connects)
            assertEquals(
                "speaker",
                f.session.queue.value
                    ?.queueId,
            )

            f.session.setSpeakerTarget(null)
            runCurrent()
            assertEquals(CastConnectionState.Off, f.session.connection.value)
            assertEquals(MaConnectionState.Disconnected(), f.fake.connection.value)
            assertNull(f.session.queue.value)
            assertEquals(emptyList<MaPlayer>(), f.session.players.value)
        }

    @Test
    fun resetsTheIdleOutputOnlyAfterAnUninterruptedHourAndConfirmedDetachment() =
        runTest {
            val f = Fixture(this)
            f.fake.updatePlayer("leader") { it.copy(groupMembers = listOf("leader", "speaker")) }
            f.fake.updatePlayer("speaker") { it.copy(syncedTo = "leader") }
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.fake.playMedia("leader", listOf("opensubsonic://track/song"), MaQueueOption.Replace)
            val observer = observeIdleOutput(f)

            tick(HOUR_MS)
            assertEquals(emptyList<String>(), observer.released)
            f.fake.pause("leader")
            tick(HOUR_MS - 1)
            assertEquals(emptyList<String>(), groupingCommands(f))

            f.fake.resume("leader")
            tick(1)
            assertNull(observer.checkpoint)
            f.fake.pause("leader")
            f.fake.commands.clear()
            tick(HOUR_MS - 1)
            assertEquals(emptyList<String>(), groupingCommands(f))
            tick(1)

            assertEquals(listOf("players/cmd/set_members"), groupingCommands(f))
            assertEquals(emptyList<String>(), observer.released)
            assertEquals(
                emptyList<String>(),
                f.fake.commands.filter {
                    it.startsWith("player_queues/pause ") ||
                        it.startsWith("player_queues/play") || it.startsWith("player_queues/resume ")
                },
            )
            f.fake.settleGroupChanges()
            runCurrent()
            assertEquals(listOf("speaker"), observer.released)
            assertNull(
                f.session.playerSnapshot.value["speaker"]
                    ?.syncedTo,
            )
        }

    @Test
    fun rechecksAnExpiredCheckpointWhenTheCastConnectionReturns() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            val firstObserver = observeIdleOutput(f)
            tick(1_000)
            val saved = checkNotNull(firstObserver.checkpoint)
            firstObserver.job.cancel()
            f.offline.value = true
            tick(HOUR_MS)
            val restartedObserver = observeIdleOutput(f, saved)
            runCurrent()
            assertEquals(emptyList<String>(), restartedObserver.released)
            f.offline.value = false
            tick(10)
            assertEquals(listOf("speaker"), restartedObserver.released)
        }

    @Test
    fun refusesToReleaseAnExpiredOutputIfMusicHasResumed() =
        runTest {
            val f = Fixture(this)
            f.fake.updatePlayer("leader") { it.copy(groupMembers = listOf("leader", "speaker")) }
            f.fake.updatePlayer("speaker") { it.copy(syncedTo = "leader") }
            f.session.setSpeakerTarget("speaker")
            tick(10)
            val expired = CompletableDeferred<CastSession.IdleOutput>()
            backgroundScope.launch {
                expired.complete(f.session.idleOutputExpirations(MutableStateFlow("speaker"), { null }, { _, _ -> }).first())
            }
            tick(HOUR_MS)
            f.fake.playMedia("leader", listOf("opensubsonic://track/song"), MaQueueOption.Replace)
            runCurrent()

            val released = mutableListOf<String>()
            f.session.releaseIdleOutput(expired.await()) { released += "speaker" }

            assertEquals(emptyList<String>(), released)
            assertEquals(emptyList<String>(), groupingCommands(f))
            assertEquals(MaPlaybackState.Playing, f.fake.queue("leader").state)
        }

    private class IdleObserver(
        var checkpoint: Pair<String, Long>?,
    ) {
        val released = mutableListOf<String>()
        lateinit var job: kotlinx.coroutines.Job
    }

    private fun TestScope.observeIdleOutput(
        f: Fixture,
        checkpoint: Pair<String, Long>? = null,
    ): IdleObserver {
        val observation = IdleObserver(checkpoint)
        val speaker = MutableStateFlow<String?>("speaker")
        observation.job =
            backgroundScope.launch {
                f.session
                    .idleOutputExpirations(speaker, { observation.checkpoint }, { _, saved -> observation.checkpoint = saved })
                    .collect { expired ->
                        f.session.releaseIdleOutput(expired) {
                            observation.released += expired.playerId
                            speaker.value = null
                        }
                    }
            }
        return observation
    }

    @Test
    fun offlinePreventsColdStartConnectionAndClosesAnActiveSocket() =
        runTest {
            val f = Fixture(this)
            f.offline.value = true
            f.session.setForeground(true)
            tick(40_000)
            assertEquals(0, f.connects)
            f.offline.value = false
            tick(10)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
            f.offline.value = true
            runCurrent()
            assertEquals(CastConnectionState.Offline, f.session.connection.value)
            assertEquals(MaConnectionState.Disconnected(), f.fake.connection.value)
        }

    @Test
    fun rejectsUnreadableAndRefusedTokensWithoutRetryUntilReplacement() =
        runTest {
            val f = Fixture(this)
            f.settings.value = f.settings.value.copy(tokenCiphertext = "unreadable")
            f.session.setForeground(true)
            runCurrent()
            assertEquals(CastConnectionState.NeedsToken, f.session.connection.value)
            assertEquals(0, f.connects)

            f.settings.value = f.settings.value.copy(tokenCiphertext = "stale")
            tick(10)
            assertEquals(CastConnectionState.NeedsToken, f.session.connection.value)
            assertEquals(1, f.connects)
            f.network.emit(true)
            f.session.setForeground(false)
            runCurrent()
            f.session.setForeground(true)
            tick(40_000)
            assertEquals(1, f.connects)
            assertEquals(CastConnectionState.NeedsToken, f.session.connection.value)

            f.settings.value = f.settings.value.copy(tokenCiphertext = TOKEN)
            tick(10)
            assertEquals(2, f.connects)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
        }

    @Test
    fun dropRetriesWithBackoffAndResnapshotsPlayersAndLeaderQueue() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            assertEquals(listOf("players/all", "player_queues/get speaker"), f.fake.commands)

            f.fake.dropConnection()
            runCurrent()
            f.fake.updatePlayer("speaker") { it.copy(syncedTo = "leader", displayName = "Changed during outage") }
            f.failedConnects = 1
            // Within the grace period a drop reads as reconnecting, not as an unreachable server.
            assertEquals(CastConnectionState.Connecting, f.session.connection.value)
            assertNull(f.session.queue.value)
            tick(999)
            assertEquals(1, f.connects)
            tick(11)
            assertEquals(2, f.connects)
            assertEquals(CastConnectionState.Connecting, f.session.connection.value)
            tick(1_999)
            assertEquals(2, f.connects)
            tick(111)
            assertEquals(3, f.connects)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
            assertEquals(
                "leader",
                f.session.queue.value
                    ?.queueId,
            )
            assertEquals(
                "Changed during outage",
                f.session.players.value
                    .first()
                    .displayName,
            )
            assertEquals(
                listOf("players/all", "player_queues/get speaker", "players/all", "player_queues/get leader"),
                f.fake.commands,
            )
        }

    @Test
    fun networkLossDisconnectsAndASameAvailabilityReportChecksTheSocketInsteadOfReplacingIt() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.network.emit(false)
            tick(40_000)
            assertEquals(1, f.connects)
            assertEquals(CastConnectionState.Unreachable, f.session.connection.value)
            assertEquals(MaConnectionState.Disconnected(), f.fake.connection.value)

            f.network.emit(true)
            tick(10)
            assertEquals(2, f.connects)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)

            // A healthy socket survives a repeated report: one check, no reconnect, no re-read.
            f.network.emit(true)
            f.network.emit(true)
            tick(10)
            assertEquals(2, f.connects)
            assertEquals(1, f.fake.commands.count { it == "info" })
            assertEquals(2, f.fake.commands.count { it == "players/all" })
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
        }

    @Test
    fun aSameAvailabilityReportReplacesASocketThatStoppedAnswering() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.fake.unresponsive = true
            f.network.emit(true)
            tick(2_999)
            assertEquals(1, f.connects)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
            f.fake.unresponsive = false
            tick(11)
            assertEquals(2, f.connects)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
            assertEquals(2, f.fake.commands.count { it == "player_queues/get speaker" })
        }

    @Test
    fun aNetworkReportDuringABackoffRetriesAtOnce() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.failedConnects = 5
            f.fake.dropConnection()
            tick(32_000)
            assertEquals(6, f.connects)

            f.network.emit(true)
            runCurrent()
            assertEquals(7, f.connects)
            tick(10)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
        }

    @Test
    fun thePickerKeepsItsSpeakersThroughABriefReconnect() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(110)
            val speakers = f.session.players.value
            assertEquals(2, speakers.size)

            // A socket that stops answering a check is replaced at once, without a backoff.
            val pendingPlayers = CompletableDeferred<Unit>()
            f.playerRead = pendingPlayers
            f.fake.unresponsive = true
            f.network.emit(true)
            tick(3_150)
            assertEquals(2, f.connects)
            assertEquals(CastConnectionState.Connecting, f.session.connection.value)
            assertEquals(emptyMap<String, MaPlayer>(), f.session.playerSnapshot.value)
            assertEquals(speakers, f.session.players.value)

            pendingPlayers.complete(Unit)
            tick(100)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
            assertEquals(speakers, f.session.players.value)
        }

    @Test
    fun openingTheAppChecksAHealthySocketWithoutReconnecting() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            val states = recordStates(f)
            f.session.setForeground(true)
            tick(10)
            f.session.setForeground(false)
            f.session.setForeground(true)
            tick(10)
            assertEquals(1, f.connects)
            assertEquals(2, f.fake.commands.count { it == "info" })
            assertEquals(listOf(CastConnectionState.Connected), states)
        }

    @Test
    fun openingTheAppReplacesADeadSocketWithinTheCheckTimeout() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.fake.unresponsive = true
            f.session.setForeground(true)
            tick(2_999)
            assertEquals(1, f.connects)
            f.fake.unresponsive = false
            tick(11)
            assertEquals(2, f.connects)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
        }

    @Test
    fun openingTheAppDuringALongBackoffRetriesAtOnceAndResetsIt() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.failedConnects = 6
            f.fake.dropConnection()
            // Backoffs of 1, 2, 4, 8 and 16 s: the sixth attempt fails at 31 s and waits 30 s.
            tick(32_000)
            assertEquals(6, f.connects)
            assertEquals(CastConnectionState.Unreachable, f.session.connection.value)

            f.session.setForeground(true)
            runCurrent()
            assertEquals(7, f.connects)
            assertEquals(CastConnectionState.Connecting, f.session.connection.value)
            tick(10)
            // That attempt failed too; the backoff starts again at 1 s.
            tick(1_000)
            assertEquals(8, f.connects)
            tick(10)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
        }

    @Test
    fun openingTheAppTriesOnceWhenTheNetworkReportIsStuckAtFalse() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.network.emit(false)
            tick(40_000)
            assertEquals(1, f.connects)
            assertEquals(CastConnectionState.Unreachable, f.session.connection.value)

            f.session.setForeground(true)
            tick(10)
            assertEquals(2, f.connects)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
            // The stale report alone doesn't close the socket it just opened; a new loss does.
            tick(40_000)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
            f.network.emit(false)
            runCurrent()
            assertEquals(MaConnectionState.Disconnected(), f.fake.connection.value)
            tick(40_000)
            assertEquals(2, f.connects)
        }

    @Test
    fun aShortDropNeverShowsUnreachableAndALongOneShowsItOnceAndKeepsIt() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            val short = recordStates(f)
            f.failedConnects = 1
            f.fake.dropConnection()
            tick(4_000)
            assertEquals(3, f.connects)
            assertEquals(
                listOf(CastConnectionState.Connected, CastConnectionState.Connecting, CastConnectionState.Connected),
                short.distinctConsecutive(),
            )

            val long = recordStates(f)
            f.failedConnects = 4
            f.fake.dropConnection()
            tick(4_999)
            assertEquals(CastConnectionState.Connecting, f.session.connection.value)
            tick(1)
            assertEquals(CastConnectionState.Unreachable, f.session.connection.value)
            // Three more failed retries keep it steady; the attempt after the 16 s backoff connects.
            tick(30_000)
            assertEquals(8, f.connects)
            assertEquals(
                listOf(
                    CastConnectionState.Connected,
                    CastConnectionState.Connecting,
                    CastConnectionState.Unreachable,
                    CastConnectionState.Connected,
                ),
                long.distinctConsecutive(),
            )
        }

    private fun TestScope.recordStates(f: Fixture): List<CastConnectionState> {
        val states = mutableListOf<CastConnectionState>()
        backgroundScope.launch { f.session.connection.collect { states += it } }
        runCurrent()
        return states
    }

    private fun List<CastConnectionState>.distinctConsecutive() = filterIndexed { index, state -> index == 0 || this[index - 1] != state }

    @Test
    fun speakerEventsDebounceRedrawsButImmediatelyRouteTheQueue() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(110)
            assertEquals(listOf(MaPlayer("speaker"), MaPlayer("leader")), f.session.players.value)

            f.fake.addPlayer(MaPlayer("guest"))
            f.fake.updatePlayer("speaker") { it.copy(syncedTo = "leader") }
            f.fake.removePlayer("guest")
            runCurrent()
            assertEquals(
                "leader",
                f.session.queue.value
                    ?.queueId,
            )
            assertNull(
                f.session.players.value
                    .first()
                    .syncedTo,
            )
            tick(100)
            assertEquals(listOf(MaPlayer("speaker", syncedTo = "leader"), MaPlayer("leader")), f.session.players.value)

            f.fake.addPlayer(MaPlayer("guest"))
            tick(100)
            assertEquals(
                "guest",
                f.session.players.value
                    .last()
                    .playerId,
            )
            f.fake.removePlayer("speaker")
            tick(100)
            assertNull(f.session.queue.value)
            assertEquals(
                listOf("leader", "guest"),
                f.session.players.value
                    .map { it.playerId },
            )
        }

    @Test
    fun eventsDuringInitialReadsWinOverOlderSnapshots() =
        runTest {
            val f = Fixture(this)
            f.playerRead = CompletableDeferred()
            f.queueRead = CompletableDeferred()
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.fake.updatePlayer("speaker") { it.copy(displayName = "New name") }
            runCurrent()
            f.playerRead?.complete(Unit)
            tick(100)
            val playerName =
                f.session.players.value
                    .first()
                    .displayName
            f.fake.playMedia("speaker", listOf("opensubsonic://track/example"), MaQueueOption.Replace)
            runCurrent()
            f.queueRead?.complete(Unit)
            runCurrent()
            assertEquals(
                "New name" to 1,
                playerName to
                    f.session.queue.value
                        ?.items,
            )
        }

    @Test
    fun settingsProbeHasExclusiveAccessToTheSocket() =
        runTest {
            val f = Fixture(this)
            f.session.setForeground(true)
            tick(10)
            f.access.probe {
                assertEquals(MaConnectionState.Disconnected(), f.fake.connection.value)
                runCurrent()
                assertEquals(CastConnectionState.Off, f.session.connection.value)
                tick(10)
                assertEquals(1, f.connects)
            }
            tick(10)
            assertEquals(2, f.connects)
            assertEquals(CastConnectionState.Connected, f.session.connection.value)
        }

    @Test
    fun activePagesLoad200AtATimeAndRefreshOnlyForTheTargetQueue() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.fake.playMedia("speaker", List(205) { "opensubsonic://track/song-$it" }, MaQueueOption.Replace)
            val presenter =
                object : PagingDataPresenter<CastQueueItem>(StandardTestDispatcher(testScheduler)) {
                    override suspend fun presentPagingDataEvent(event: PagingDataEvent<CastQueueItem>) = Unit
                }
            backgroundScope.launch {
                f.session.queueItems.collectLatest { presenter.collectFrom(it) }
            }
            runCurrent()
            assertEquals(200, presenter.size)
            assertEquals("song-0", presenter.peek(0)?.songId)
            presenter[199]
            runCurrent()
            assertEquals(205, presenter.size)
            assertEquals("song-204", presenter.peek(204)?.songId)
            val firstTwo = listOf("player_queues/items speaker 200 0", "player_queues/items speaker 200 200")
            assertEquals(firstTwo, f.fake.commands.filter { it.startsWith("player_queues/items") })

            f.events.emit(MaEvent.QueueItemsUpdated("leader"))
            runCurrent()
            assertEquals(firstTwo, f.fake.commands.filter { it.startsWith("player_queues/items") })
            f.fake.playMedia("speaker", listOf("opensubsonic://track/replacement"), MaQueueOption.Replace)
            runCurrent()
            assertEquals(1, presenter.size)
            assertEquals("replacement", presenter.peek(0)?.songId)
            assertEquals(
                "replacement",
                f.session.currentItem.value
                    ?.songId,
            )

            f.session.setSpeakerTarget(null)
            runCurrent()
            assertEquals(0, presenter.size)
        }

    @Test
    fun fullQueueUpdatesAndStandaloneSeekEventsResetTheClock() =
        runTest {
            val f = Fixture(this)
            f.session.setSpeakerTarget("speaker")
            tick(10)
            f.events.emit(MaEvent.QueueUpdated(MaPlayerQueue("speaker", state = MaPlaybackState.Playing, elapsedTime = 10.0)))
            tick(500)
            assertEquals(10_500L, f.session.positionMs())

            f.events.emit(MaEvent.QueueTimeUpdated("leader", 40.0))
            tick(500)
            assertEquals(11_000L, f.session.positionMs())

            f.events.emit(MaEvent.QueueTimeUpdated("speaker", 40.0))
            tick(500)
            assertEquals(40_500L, f.session.positionMs())

            f.events.emit(MaEvent.QueueUpdated(MaPlayerQueue("speaker", state = MaPlaybackState.Paused, elapsedTime = 41.0)))
            tick(500)
            assertEquals(41_000L, f.session.positionMs())
        }

    @Test
    fun volumeDragSendsAtMostOncePerIntervalAndFlushesTheFinalValue() =
        runTest {
            val f = Fixture(this)
            f.fake.updatePlayer("speaker") { it.copy(volumeLevel = 4, volumeControl = "native") }
            f.session.setForeground(true)
            tick(10)
            val controls = f.session.speakerControls

            controls.volume("speaker", group = false, level = 5, finished = false)
            runCurrent()
            tick(149)
            controls.volume("speaker", group = false, level = 6, finished = false)
            runCurrent()
            tick(1)
            controls.volume("speaker", group = false, level = 7, finished = false)
            runCurrent()
            controls.volume("speaker", group = false, level = 8, finished = true)
            tick(100)

            assertEquals(
                listOf("players/cmd/volume_set speaker 5", "players/cmd/volume_set speaker 7", "players/cmd/volume_set speaker 8"),
                f.fake.commands.filter { it.startsWith("players/cmd/") },
            )
            assertEquals(
                8,
                f.session.players.value
                    .first { it.playerId == "speaker" }
                    .volumeLevel,
            )
        }

    @Test
    fun groupVolumeUsesTheLeaderWhileIndividualVolumeAndMuteUseTheirOwnSpeaker() =
        runTest {
            val f = Fixture(this)
            f.fake.updatePlayer("leader") {
                it.copy(volumeLevel = 10, groupVolume = 10, volumeControl = "native", groupMembers = listOf("leader", "speaker"))
            }
            f.fake.updatePlayer("speaker") {
                it.copy(volumeLevel = 5, volumeControl = "native", muteControl = "native", volumeMuted = false, syncedTo = "leader")
            }
            f.session.setForeground(true)
            tick(10)
            val controls = f.session.speakerControls

            controls.volume("leader", group = true, level = 8, finished = true)
            tick(100)
            assertEquals(
                8,
                f.session.players.value
                    .first { it.playerId == "leader" }
                    .groupVolume,
            )
            assertEquals(
                4,
                f.session.players.value
                    .first { it.playerId == "speaker" }
                    .volumeLevel,
            )

            controls.volume("speaker", group = false, level = 3, finished = true)
            controls.mute("speaker", true)
            tick(100)
            assertEquals(
                listOf("players/cmd/group_volume leader 8", "players/cmd/volume_set speaker 3", "players/cmd/volume_mute speaker true"),
                f.fake.commands.filter { it.startsWith("players/cmd/") },
            )
            assertEquals(
                true,
                f.session.players.value
                    .first { it.playerId == "speaker" }
                    .volumeMuted,
            )
        }

    @Test
    fun unsupportedControlsDoNotSendCommands() =
        runTest {
            val f = Fixture(this)
            f.fake.updatePlayer("speaker") {
                it.copy(volumeLevel = 10, groupVolume = 10, volumeControl = "none", muteControl = "none", volumeMuted = false)
            }
            f.session.setForeground(true)
            tick(10)
            val controls = f.session.speakerControls
            controls.volume("speaker", group = false, level = 5, finished = true)
            controls.volume("speaker", group = true, level = 5, finished = true)
            controls.mute("speaker", true)
            runCurrent()
            assertEquals(emptyList<String>(), f.fake.commands.filter { it.startsWith("players/cmd/") })
        }

    private fun TestScope.tick(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    @Test
    fun waitsForFollowerBeforeAcceptingLeaderRemovalAndFollowsTheQueue() =
        runTest {
            val f = startGrouping()
            var nextTarget: String? = null
            val follow: suspend (String) -> Unit = {
                nextTarget = it
                f.session.setSpeakerTarget(it)
            }
            launch { f.session.setGrouped("leader", "speaker", true, follow) }
            runCurrent()
            assertEquals(GroupChange("speaker"), f.session.groups.change.value)
            f.session.setGrouped("leader", "leader", false, follow)
            assertEquals(emptyList<String>(), f.fake.commands.filter { it.startsWith("players/cmd/ungroup") })
            f.fake.settleGroupChanges()
            runCurrent()
            assertNull(f.session.groups.change.value)

            launch { f.session.setGrouped("leader", "leader", false, follow) }
            runCurrent()
            assertNull(nextTarget)
            assertEquals(GroupChange("leader"), f.session.groups.change.value)
            f.fake.playMedia("leader", listOf("opensubsonic://track/old"), MaQueueOption.Replace)
            f.fake.settleGroupChanges()
            runCurrent()
            assertEquals("speaker", nextTarget)
            assertEquals(MaPlaybackState.Paused, f.fake.queue("leader").state)
            assertEquals(MaPlaybackState.Playing, f.fake.queue("speaker").state)
            assertEquals(
                1,
                f.session.queue.value
                    ?.items,
            )
        }

    @Test
    fun waitsForFollowerToLeaveBeforeCompleting() =
        runTest {
            val f = startGrouping()
            f.fake.playMedia("speaker", listOf("opensubsonic://track/old"), MaQueueOption.Replace)
            f.fake.setMembers("leader", add = listOf("speaker"))
            f.fake.settleGroupChanges()
            runCurrent()

            launch { f.session.setGrouped("leader", "speaker", false) { error("Leader stays selected") } }
            runCurrent()
            assertEquals(GroupChange("speaker"), f.session.groups.change.value)
            assertEquals(MaPlaybackState.Playing, f.fake.queue("speaker").state)
            f.fake.settleGroupChanges()
            runCurrent()
            assertNull(f.session.groups.change.value)
            assertEquals(MaPlaybackState.Paused, f.fake.queue("speaker").state)
            assertEquals(MaPlaybackState.Playing, f.fake.queue("leader").state)
            assertNull(
                f.session.playerSnapshot.value["speaker"]
                    ?.syncedTo,
            )
        }

    @Test
    fun movesQueueToPreferredLeaderBeforeDetachingAndRegroupingFollowers() =
        runTest {
            val f = startGrouping()
            f.settings.value = f.settings.value.copy(preferredGroupLeader = "preferred")
            f.fake.addPlayer(MaPlayer("preferred", canGroupWith = listOf("leader", "speaker")))
            f.fake.setMembers("leader", add = listOf("speaker"))
            f.fake.settleGroupChanges()
            runCurrent()
            f.fake.commands.clear()

            launch {
                f.session.setGrouped("leader", "preferred", true, f.session::setSpeakerTarget)
            }
            runCurrent()
            assertEquals(listOf("player_queues/transfer", "players/cmd/set_members"), groupingCommands(f))
            assertEquals(
                "preferred",
                f.session.queue.value
                    ?.queueId,
            )
            assertEquals(
                1,
                f.session.queue.value
                    ?.items,
            )
            f.fake.settleGroupChanges()
            runCurrent()
            assertEquals(listOf("player_queues/transfer", "players/cmd/set_members", "players/cmd/set_members"), groupingCommands(f))
            assertEquals(GroupChange("preferred"), f.session.groups.change.value)
            f.fake.updatePlayer("speaker") { it.copy(syncedTo = "preferred") }
            runCurrent()
            assertEquals(GroupChange("preferred"), f.session.groups.change.value)
            f.fake.settleGroupChanges()
            runCurrent()
            assertNull(f.session.groups.change.value)
            assertEquals(
                "preferred",
                f.session.playerSnapshot.value["speaker"]
                    ?.syncedTo,
            )
            assertEquals(
                "preferred",
                f.session.playerSnapshot.value["leader"]
                    ?.syncedTo,
            )
        }

    @Test
    fun timeoutBlocksNewChangesAndRecoveryWaitsForConfirmedUngroup() =
        runTest {
            val f = startGrouping()
            launch { f.session.setGrouped("leader", "speaker", true) {} }
            runCurrent()
            tick(10_000)
            assertEquals(GroupChange("speaker", recovery = true), f.session.groups.change.value)
            f.session.setGrouped("leader", "leader", false) {}
            assertEquals(listOf("players/cmd/set_members"), groupingCommands(f))

            launch { f.session.recoverGroup("speaker") }
            runCurrent()
            assertEquals(GroupChange("speaker"), f.session.groups.change.value)
            assertEquals(listOf("players/cmd/set_members", "players/cmd/ungroup"), groupingCommands(f))
            f.fake.settleGroupChanges()
            runCurrent()
            assertNull(f.session.groups.change.value)
            assertNull(
                f.session.playerSnapshot.value["speaker"]
                    ?.syncedTo,
            )
        }

    @Test
    fun restoresPositionOnlyAfterTheJoinConfirmsAndTheSameTrackRestarts() =
        runTest {
            val f = startGrouping()
            f.fake.seek("leader", 42)
            runCurrent()
            f.fake.commands.clear()

            launch { f.session.setGrouped("leader", "speaker", true) {} }
            runCurrent()
            f.fake.seek("leader", 0)
            runCurrent()
            assertEquals(listOf("player_queues/seek leader 0"), f.fake.commands.filter { it.startsWith("player_queues/seek") })

            f.fake.settleGroupChanges()
            runCurrent()
            assertEquals(42.0, f.fake.queue("leader").elapsedTime, 0.0)
        }

    @Test
    fun doesNotSeekWhenTheGroupKeepsPlayingOrAdvancesToAnotherTrack() =
        runTest {
            val f = startGrouping()
            f.fake.seek("leader", 42)
            runCurrent()
            launch { f.session.setGrouped("leader", "speaker", true) {} }
            runCurrent()
            f.fake.commands.clear()

            f.fake.settleGroupChanges()
            runCurrent()
            assertEquals(emptyList<String>(), f.fake.commands.filter { it.startsWith("player_queues/seek") })

            f.fake.addPlayer(MaPlayer("extra"))
            f.fake.updatePlayer("leader") { it.copy(canGroupWith = it.canGroupWith + "extra") }
            runCurrent()
            launch { f.session.setGrouped("leader", "extra", true) {} }
            runCurrent()
            f.fake.playMedia("leader", listOf("opensubsonic://track/different"), MaQueueOption.Replace, null, null)
            f.fake.settleGroupChanges()
            runCurrent()
            assertEquals(emptyList<String>(), f.fake.commands.filter { it.startsWith("player_queues/seek") })
        }

    @Test
    fun hidesThePreviousOccurrenceDuringAQueueReplacementUntilTheNewTrackArrives() =
        runTest {
            val f = startGrouping()
            val previous =
                f.session.playbackQueue
                    .first()
                    ?.currentItem
            checkNotNull(previous)
            val accepted = CompletableDeferred<Unit>()
            val ready = CompletableDeferred<Unit>()
            launch {
                f.session.commandQueue("leader", replacingQueue = true) { id, _ ->
                    ready.complete(Unit)
                    accepted.await()
                    playMedia(id, listOf("opensubsonic://track/new"), MaQueueOption.Replace, null, null)
                }
            }
            ready.await()
            assertEquals(
                previous,
                f.session.queue.value
                    ?.currentItem,
            )
            assertNull(f.session.playbackQueue.first())
            accepted.complete(Unit)
            runCurrent()
            assertEquals(
                "new",
                f.session.playbackQueue
                    .first()
                    ?.currentItem
                    ?.mediaItem
                    ?.itemId,
            )
        }

    @Test
    fun showsThePreviousOccurrenceAgainIfReplacementFails() =
        runTest {
            val f = startGrouping()
            val before = f.session.playbackQueue.first()
            try {
                f.session.commandQueue("leader", replacingQueue = true) { _, _ -> throw MusicAssistantException.Disconnected() }
            } catch (_: MusicAssistantException.Disconnected) {
                assertEquals(before, f.session.playbackQueue.first())
            }
        }

    private suspend fun TestScope.startGrouping(): Fixture {
        val f = Fixture(this)
        f.fake.updatePlayer("leader") { it.copy(canGroupWith = listOf("speaker", "preferred")) }
        f.session.setSpeakerTarget("leader")
        tick(10)
        f.fake.playMedia("leader", listOf("opensubsonic://track/example"), MaQueueOption.Replace, null, null)
        runCurrent()
        return f
    }

    @Test
    fun recordsThirtySecondsOnlyWhenTheCurrentItemChanges() =
        runTest {
            val f = historyFixture()
            val first = historyItem("first")
            f.events.emit(MaEvent.QueueUpdated(historyQueue(first)))
            f.events.emit(MaEvent.MediaItemPlayed(first.mediaItem?.uri, 30.0, false))
            f.events.emit(MaEvent.QueueUpdated(historyQueue(first.copy(name = "Updated"))))
            runCurrent()
            assertEquals(emptyList<PlayEvent>(), f.history)

            val second = historyQueue(historyItem("second"))
            f.events.emit(MaEvent.QueueUpdated(second))
            f.events.emit(MaEvent.QueueUpdated(second))
            runCurrent()
            assertEquals(
                PlayEvent(
                    sourceId = 1,
                    songId = "song-first",
                    playedAt = 100,
                    title = "Track first",
                    artist = "Test artist",
                    album = null,
                    durationMs = 120_000,
                    listenedMs = 30_000,
                ),
                f.history.single(),
            )
        }

    @Test
    fun skipsShortPlaysAndDoesNotCarryProgressIntoTheNextItem() =
        runTest {
            val f = historyFixture()
            val first = historyItem("first")
            val second = historyItem("second")
            f.events.emit(MaEvent.QueueUpdated(historyQueue(first)))
            f.events.emit(MaEvent.MediaItemPlayed(first.mediaItem?.uri, 30.0, false))
            f.events.emit(MaEvent.MediaItemPlayed(first.mediaItem?.uri, 29.0, false))
            f.events.emit(MaEvent.QueueUpdated(historyQueue(second)))
            f.events.emit(MaEvent.MediaItemPlayed(first.mediaItem?.uri, 35.0, false))
            f.events.emit(MaEvent.QueueUpdated(historyQueue(historyItem("third"))))
            runCurrent()
            assertEquals(emptyList<PlayEvent>(), f.history)
        }

    @Test
    fun ignoresUnattributedProgressAndRecordsTheOutgoingItemWhenTheQueueEmpties() =
        runTest {
            val f = historyFixture()
            val item = historyItem("first")
            f.events.emit(MaEvent.MediaItemPlayed(item.mediaItem?.uri, 35.0, false))
            f.events.emit(MaEvent.QueueUpdated(historyQueue(item)))
            f.events.emit(MaEvent.QueueUpdated(historyQueue(null)))
            runCurrent()
            assertEquals(emptyList<PlayEvent>(), f.history)

            val unknown = item.copy(streamDetails = null)
            f.events.emit(MaEvent.QueueUpdated(historyQueue(unknown)))
            f.events.emit(MaEvent.MediaItemPlayed(unknown.mediaItem?.uri, 35.0, false))
            f.events.emit(MaEvent.QueueUpdated(historyQueue(null)))
            runCurrent()
            assertEquals(emptyList<PlayEvent>(), f.history)

            f.events.emit(MaEvent.QueueUpdated(historyQueue(item)))
            f.events.emit(MaEvent.MediaItemPlayed(item.mediaItem?.uri, 35.5, false))
            f.events.emit(MaEvent.QueueUpdated(historyQueue(null)))
            runCurrent()
            assertEquals(35_500L, f.history.single().listenedMs)
        }

    @Test
    fun reconnectDoesNotRecordAnOccurrenceFromBeforeTheDrop() =
        runTest {
            val f = historyFixture()
            val item = historyItem("first")
            f.events.emit(MaEvent.QueueUpdated(historyQueue(item)))
            f.events.emit(MaEvent.MediaItemPlayed(item.mediaItem?.uri, 30.0, false))
            runCurrent()
            f.fake.disconnect()
            runCurrent()
            tick(1_010)
            f.events.emit(MaEvent.QueueUpdated(historyQueue(historyItem("second"))))
            runCurrent()
            assertEquals(emptyList<PlayEvent>(), f.history)
        }

    @Test
    fun usesTheMirroredSongSnapshotForHistory() =
        runTest {
            val song =
                Song(
                    sourceId = 1,
                    id = "song-first",
                    albumId = "album-id",
                    artistId = "artist-id",
                    title = "Mirror title",
                    album = "Mirror album",
                    artist = "Mirror artist",
                    duration = 180,
                    track = null,
                    disc = null,
                    starred = null,
                    libraryId = "folder",
                )
            val f = historyFixture(song)
            val item = historyItem("first")
            f.events.emit(MaEvent.QueueUpdated(historyQueue(item)))
            f.events.emit(MaEvent.MediaItemPlayed(item.mediaItem?.uri, 45.0, false))
            f.events.emit(MaEvent.QueueUpdated(historyQueue(null)))
            runCurrent()
            assertEquals(
                PlayEvent(
                    sourceId = 1,
                    songId = song.id,
                    playedAt = 100,
                    title = song.title,
                    artist = song.artist,
                    album = song.album,
                    durationMs = 180_000,
                    listenedMs = 45_000,
                    libraryId = song.libraryId,
                    artistId = song.artistId,
                    albumId = song.albumId,
                ),
                f.history.single(),
            )
        }

    private fun TestScope.historyFixture(song: Song? = null): Fixture {
        val f = Fixture(this, song)
        f.session.setSpeakerTarget("speaker")
        tick(10)
        return f
    }

    private fun historyQueue(item: MaQueueItem?) = MaPlayerQueue(queueId = "speaker", currentItem = item)

    private fun historyItem(id: String) =
        MaQueueItem(
            queueItemId = id,
            streamDetails = MaStreamDetails("opensubsonic", "song-$id"),
            mediaItem =
                MaMediaItem(
                    uri = "library://track/$id",
                    itemId = id,
                    provider = "library",
                    name = "Track $id",
                    mediaType = "track",
                    artistNames = listOf("Test artist"),
                    durationSeconds = 120.0,
                ),
        )

    private fun groupingCommands(f: Fixture): List<String> =
        f.fake.commands
            .filter { it.startsWith("players/cmd/") || it.startsWith("player_queues/transfer ") }
            .map { it.substringBefore(' ') }

    private class Fixture(
        scope: TestScope,
        song: Song? = null,
    ) {
        val fake = FakeMusicAssistantApi(listOf(MaPlayer("speaker"), MaPlayer("leader")), validToken = TOKEN)
        val settings = MutableStateFlow(MusicAssistantSettings(enabled = true, url = URL, sourceId = 1, tokenCiphertext = TOKEN))
        val source = MutableStateFlow<Long?>(1)
        val offline = MutableStateFlow(false)
        val network = MutableSharedFlow<Boolean>(replay = 1).apply { tryEmit(true) }
        val history = mutableListOf<PlayEvent>()
        val access = MusicAssistantConnectionAccess()
        val events = MutableSharedFlow<MaEvent>()
        var connects = 0
        var failedConnects = 0
        var playerRead: CompletableDeferred<Unit>? = null
        var queueRead: CompletableDeferred<Unit>? = null

        private val api =
            object : MusicAssistantApi by fake {
                override val events = merge(fake.events, this@Fixture.events)

                override suspend fun connect(
                    url: String,
                    token: String,
                ): MaConnectionState.Connected {
                    connects++
                    delay(10)
                    if (failedConnects > 0) {
                        failedConnects--
                        throw MusicAssistantException.Disconnected()
                    }
                    return fake.connect(url, token)
                }

                override suspend fun players(): List<MaPlayer> {
                    val snapshot = fake.players()
                    playerRead?.await()
                    return snapshot
                }

                override suspend fun queue(queueId: String): MaPlayerQueue {
                    val snapshot = fake.queue(queueId)
                    queueRead?.await()
                    return snapshot
                }
            }

        val session =
            CastSession(
                api,
                settings,
                source,
                offline,
                network,
                { it.takeUnless { it == "unreadable" } },
                scope.backgroundScope,
                mapper =
                    CastQueueMapper(
                        {
                            sourceId,
                            ids,
                            ->
                            listOfNotNull(song?.takeIf { it.sourceId == sourceId && it.id in ids }?.let { AlbumSongItem(it, null) })
                        },
                        { _, _ -> null },
                    ),
                wallTimeMs = { 100_000 + scope.testScheduler.currentTime },
                nowMs = { scope.testScheduler.currentTime },
                access = access,
                savePlay = { history += it },
            )
    }

    private companion object {
        const val URL = "https://music.example.test"
        const val TOKEN = "test-token"
        const val HOUR_MS = 3_600_000L
    }
}
