package com.subtracks.data.musicassistant

import com.subtracks.data.prefs.MusicAssistantSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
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
            assertEquals(CastConnectionState.Off, f.session.connection.value)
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
            assertEquals(CastConnectionState.Unreachable, f.session.connection.value)
            assertNull(f.session.queue.value)
            tick(999)
            assertEquals(1, f.connects)
            tick(11)
            assertEquals(2, f.connects)
            assertEquals(CastConnectionState.Unreachable, f.session.connection.value)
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
    fun networkLossAndSameAvailabilityRouteChangeRestartTheConnection() =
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
            f.network.emit(true)
            tick(10)
            assertEquals(3, f.connects)
            assertEquals(3, f.fake.commands.count { it == "players/all" })
            assertEquals(3, f.fake.commands.count { it == "player_queues/get speaker" })
        }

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

    private fun TestScope.tick(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    private class Fixture(
        scope: TestScope,
    ) {
        val fake = FakeMusicAssistantApi(listOf(MaPlayer("speaker"), MaPlayer("leader")), validToken = TOKEN)
        val settings = MutableStateFlow(MusicAssistantSettings(enabled = true, url = URL, sourceId = 1, tokenCiphertext = TOKEN))
        val source = MutableStateFlow<Long?>(1)
        val offline = MutableStateFlow(false)
        val network = MutableSharedFlow<Boolean>(replay = 1).apply { tryEmit(true) }
        val access = MusicAssistantConnectionAccess()
        var connects = 0
        var failedConnects = 0
        var playerRead: CompletableDeferred<Unit>? = null
        var queueRead: CompletableDeferred<Unit>? = null

        private val api =
            object : MusicAssistantApi by fake {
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
            CastSession(api, settings, source, offline, network, { it.takeUnless { it == "unreadable" } }, scope.backgroundScope, access)
    }

    private companion object {
        const val URL = "https://music.example.test"
        const val TOKEN = "test-token"
    }
}
