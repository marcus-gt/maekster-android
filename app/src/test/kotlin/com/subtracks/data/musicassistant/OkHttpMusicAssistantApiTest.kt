package com.subtracks.data.musicassistant

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.log.clearRedactedSecrets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog

// Robolectric for the real org.json and ShadowLog.
@RunWith(AndroidJUnit4::class)
class OkHttpMusicAssistantApiTest {
    private lateinit var server: MockWebServer
    private var api = OkHttpMusicAssistantApi()
    private val calls = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val url get() = server.url("/ws").toString().replaceFirst("http", "ws")

    @Before
    fun setUp() {
        ShadowLog.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        calls.cancel()
        api.disconnect()
        server.shutdown()
        clearRedactedSecrets()
    }

    @Test
    fun authIsSentOnlyAfterTheServerInfoArrives() =
        runTest {
            val ma = ScriptedMaServer(serverInfo = null)
            server.enqueue(MockResponse().withWebSocketUpgrade(ma))

            val connecting = io { api.connect(url, TOKEN) }
            ma.awaitOpen()
            assertNull("auth before the server spoke", ma.nothingFor(300))

            ma.send(ScriptedMaServer.serverInfo())
            val auth = ma.next()
            assertEquals("auth", auth.getString("command"))
            assertEquals(TOKEN, auth.getJSONObject("args").getString("token"))
            ma.reply(auth, ScriptedMaServer.AUTHENTICATED)

            val connected = connecting.await()
            assertEquals("2.10.16", connected.server.serverVersion)
            assertEquals("maekster", connected.user?.username)
            assertEquals(connected, api.connection.value)
        }

    @Test
    fun anotherSchemaVersionIsLoggedButStillConnects() =
        runTest {
            val ma = ScriptedMaServer(ScriptedMaServer.serverInfo(schemaVersion = 66))

            connect(ma)

            assertTrue(api.connection.value is MaConnectionState.Connected)
            assertTrue(logs(Log.WARN).any { it.contains("schema 66") })
        }

    @Test
    fun repliesAreRoutedByMessageIdWhileEventsInterleave() =
        runTest {
            val ma = ScriptedMaServer()
            connect(ma)
            val event = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { api.events.first() }

            val players = io { api.players() }
            val playersCommand = ma.next()
            val queue = io { api.queue("AA0000000001") }
            val queueCommand = ma.next()
            assertFalse(playersCommand.getString("message_id") == queueCommand.getString("message_id"))

            ma.send("""{"event": "queue_time_updated", "object_id": "AA0000000001", "data": 42.5}""")
            ma.reply(queueCommand, """{"queue_id": "AA0000000001", "items": 12}""")
            ma.reply(playersCommand, """[{"player_id": "AA0000000002", "display_name": "Kitchen"}]""")

            assertEquals(MaEvent.QueueTimeUpdated("AA0000000001", 42.5), event.await())
            assertEquals(12, queue.await().items)
            assertEquals(listOf("Kitchen"), players.await().map { it.displayName })
        }

    @Test
    fun partialChunksAreConcatenated() =
        runTest {
            val ma = ScriptedMaServer()
            connect(ma)

            val items = io { api.queueItems("AA0000000001", limit = 500, offset = 0) }
            val id = ma.next().getString("message_id")
            ma.send("""{"message_id": "$id", "partial": true, "result": [{"queue_item_id": "a"}, {"queue_item_id": "b"}]}""")
            ma.send("""{"message_id": "$id", "partial": true, "result": [{"queue_item_id": "c"}]}""")
            ma.send("""{"message_id": "$id", "result": [{"queue_item_id": "d"}]}""")

            assertEquals(listOf("a", "b", "c", "d"), items.await().map { it.queueItemId })
        }

    @Test
    fun anErrorReplyIsATypedError() =
        runTest {
            val ma = ScriptedMaServer()
            connect(ma)

            val next = io { api.next("AA0000000001") }
            val id = ma.next().getString("message_id")
            ma.send("""{"message_id": "$id", "error_code": 999, "details": "Provider can not be disabled."}""")

            val error = failure<MusicAssistantException.Command>(next)
            assertEquals("player_queues/next", error.command)
            assertEquals(999, error.code)
            assertEquals("Provider can not be disabled.", error.details)
        }

    @Test
    fun anErrorReplyToAuthIsAuthFailed() =
        runTest {
            val ma = ScriptedMaServer()
            server.enqueue(MockResponse().withWebSocketUpgrade(ma))

            val connecting = io { api.connect(url, TOKEN) }
            val auth = ma.next()
            ma.send("""{"message_id": "${auth.getString("message_id")}", "error_code": 20, "details": "Invalid token"}""")

            val error = failure<MusicAssistantException.AuthFailed>(connecting)
            assertEquals(20, error.code)
            assertEquals(MaConnectionState.AuthFailed(20, "Invalid token"), api.connection.value)
        }

    @Test
    fun anAuthReplyThatIsNotAuthenticatedIsAuthFailed() =
        runTest {
            val ma = ScriptedMaServer()
            server.enqueue(MockResponse().withWebSocketUpgrade(ma))

            val connecting = io { api.connect(url, TOKEN) }
            ma.reply(ma.next(), """{"authenticated": false}""")

            failure<MusicAssistantException.AuthFailed>(connecting)
            assertEquals(MaConnectionState.AuthFailed(null, null), api.connection.value)
        }

    @Test
    fun aClosedSocketIsDisconnectedAndFailsPendingCommands() =
        runTest {
            val ma = ScriptedMaServer()
            connect(ma)

            val next = io { api.next("AA0000000001") }
            ma.next()
            ma.close()

            failure<MusicAssistantException.Disconnected>(next)
            withTimeout(5_000) { api.connection.first { it is MaConnectionState.Disconnected } }
            failure<MusicAssistantException.Disconnected>(io { api.pause("AA0000000001") })
        }

    @Test
    fun aCommandBeforeConnectingIsDisconnected() =
        runTest {
            failure<MusicAssistantException.Disconnected>(io { api.players() })
        }

    @Test
    fun aCommandWithoutAReplyTimesOut() =
        runTest {
            api = OkHttpMusicAssistantApi(commandTimeoutMillis = 300)
            val ma = ScriptedMaServer()
            connect(ma)

            val next = io { api.next("AA0000000001") }
            ma.next()

            assertEquals("player_queues/next", failure<MusicAssistantException.Timeout>(next).command)
        }

    @Test
    fun theDefaultClientPingsTheServer() {
        assertEquals(30_000, OkHttpMusicAssistantApi.defaultClient().pingIntervalMillis)
    }

    @Test
    fun theTokenNeverReachesTheLogs() =
        runTest {
            val ma = ScriptedMaServer()
            server.enqueue(MockResponse().withWebSocketUpgrade(ma))

            val connecting = io { api.connect(url, TOKEN) }
            val auth = ma.next()
            ma.send("""{"message_id": "${auth.getString("message_id")}", "error_code": 20, "details": "Invalid token $TOKEN"}""")
            failure<MusicAssistantException.AuthFailed>(connecting)

            val lines = logs(Log.VERBOSE)
            assertTrue("the refusal is logged", lines.any { it.contains("auth refused") })
            assertFalse(lines.joinToString("\n"), lines.any { it.contains(TOKEN) })
        }

    @Test
    fun commandsSendMusicAssistantsNamesAndArguments() =
        runTest {
            val ma = ScriptedMaServer()
            connect(ma)
            val q = "AA0000000001"
            val calls: List<Triple<suspend () -> Unit, String, String>> =
                listOf(
                    Triple(
                        {
                            api.playMedia(
                                q,
                                listOf("opensubsonic://album/exampleAlbumId00000002"),
                                MaQueueOption.Replace,
                                "library://track/3275",
                            )
                        },
                        "player_queues/play_media",
                        """{"queue_id": "$q", "media": "opensubsonic://album/exampleAlbumId00000002", "option": "replace", "start_item": "library://track/3275"}""",
                    ),
                    Triple(
                        { api.playMedia(q, listOf("opensubsonic://track/a", "opensubsonic://track/b"), MaQueueOption.Add) },
                        "player_queues/play_media",
                        """{"queue_id": "$q", "media": ["opensubsonic://track/a", "opensubsonic://track/b"], "option": "add"}""",
                    ),
                    Triple({ api.playPause(q) }, "player_queues/play_pause", """{"queue_id": "$q"}"""),
                    Triple({ api.resume(q) }, "player_queues/resume", """{"queue_id": "$q"}"""),
                    Triple({ api.stop(q) }, "player_queues/stop", """{"queue_id": "$q"}"""),
                    Triple({ api.previous(q) }, "player_queues/previous", """{"queue_id": "$q"}"""),
                    Triple({ api.seek(q, 90) }, "player_queues/seek", """{"queue_id": "$q", "position": 90}"""),
                    Triple({ api.playIndex(q, 3) }, "player_queues/play_index", """{"queue_id": "$q", "index": 3}"""),
                    Triple(
                        { api.playItem(q, "ceab", 12) },
                        "player_queues/play_index",
                        """{"queue_id": "$q", "index": "ceab", "seek_position": 12}""",
                    ),
                    Triple({ api.setShuffle(q, true) }, "player_queues/shuffle", """{"queue_id": "$q", "shuffle_enabled": true}"""),
                    Triple({ api.setRepeat(q, MaRepeatMode.All) }, "player_queues/repeat", """{"queue_id": "$q", "repeat_mode": "all"}"""),
                    Triple(
                        { api.deleteItem(q, "ceab") },
                        "player_queues/delete_item",
                        """{"queue_id": "$q", "item_id_or_index": "ceab"}""",
                    ),
                    Triple(
                        { api.moveItem(q, "ceab", -2) },
                        "player_queues/move_item",
                        """{"queue_id": "$q", "queue_item_id": "ceab", "pos_shift": -2}""",
                    ),
                    Triple({ api.clear(q) }, "player_queues/clear", """{"queue_id": "$q"}"""),
                    Triple(
                        { api.setMembers(q, add = listOf("AA0000000002")) },
                        "players/cmd/set_members",
                        """{"target_player": "$q", "player_ids_to_add": ["AA0000000002"]}""",
                    ),
                    Triple(
                        { api.groupMany(q, listOf("AA0000000002", "AA0000000003")) },
                        "players/cmd/group_many",
                        """{"target_player": "$q", "child_player_ids": ["AA0000000002", "AA0000000003"]}""",
                    ),
                    Triple({ api.ungroup("AA0000000002") }, "players/cmd/ungroup", """{"player_id": "AA0000000002"}"""),
                    Triple({ api.ungroupMany(listOf("AA0000000002")) }, "players/cmd/ungroup_many", """{"player_ids": ["AA0000000002"]}"""),
                    Triple(
                        { api.setVolume("AA0000000002", 5) },
                        "players/cmd/volume_set",
                        """{"player_id": "AA0000000002", "volume_level": 5}""",
                    ),
                    Triple(
                        { api.setMuted("AA0000000002", true) },
                        "players/cmd/volume_mute",
                        """{"player_id": "AA0000000002", "muted": true}""",
                    ),
                    Triple({ api.setGroupVolume(q, 2) }, "players/cmd/group_volume", """{"player_id": "$q", "volume_level": 2}"""),
                    Triple({ api.groupVolumeUp(q) }, "players/cmd/group_volume_up", """{"player_id": "$q"}"""),
                    Triple({ api.groupVolumeDown(q) }, "players/cmd/group_volume_down", """{"player_id": "$q"}"""),
                    Triple(
                        { api.transfer(q, "AA0000000003") },
                        "player_queues/transfer",
                        """{"source_queue_id": "$q", "target_queue_id": "AA0000000003", "auto_play": true}""",
                    ),
                )
            for ((call, command, args) in calls) {
                val pending = io { call() }
                val sent = ma.next()
                assertEquals(command, sent.getString("command"))
                assertEquals(command, JSONObject(args).toMap(), sent.getJSONObject("args").toMap())
                ma.reply(sent, "null")
                pending.await()
            }
        }

    @Test
    fun readsReturnTypedObjects() =
        runTest {
            val ma = ScriptedMaServer()
            connect(ma)

            val item = io { api.itemByUri("opensubsonic://track/exampleTrackId00000001") }
            val resolve = ma.next()
            assertEquals("music/item_by_uri", resolve.getString("command"))
            ma.reply(resolve, """{"item_id": "3275", "provider": "library", "uri": "library://track/3275", "media_type": "track"}""")
            assertEquals("library://track/3275", item.await().uri)

            val active = io { api.activeQueue("AA0000000002") }
            val activeCommand = ma.next()
            assertEquals(mapOf("player_id" to "AA0000000002"), activeCommand.getJSONObject("args").toMap())
            ma.reply(activeCommand, """{"queue_id": "AA0000000001", "state": "playing"}""")
            assertEquals(MaPlaybackState.Playing, active.await().state)

            val player = io { api.player("AA0000000002") }
            ma.reply(ma.next(), """{"player_id": "AA0000000002", "synced_to": "AA0000000001"}""")
            assertEquals("AA0000000001", player.await().queueId)
        }

    @Test
    fun volumesOutsideZeroToHundredAreNeverSent() =
        runTest {
            val ma = ScriptedMaServer()
            connect(ma)

            failure<IllegalArgumentException>(io { api.setVolume("AA0000000002", 101) })
            failure<IllegalArgumentException>(io { api.setGroupVolume("AA0000000001", -1) })
            assertNull(ma.nothingFor(200))
        }

    @Test
    fun anUnusableAddressIsRejected() =
        runTest {
            failure<MusicAssistantException.InvalidAddress>(io { api.connect("not a url", TOKEN) })
            assertEquals(
                "https://nas.example.ts.net:8095/ws",
                OkHttpMusicAssistantApi.socketUrl("wss://nas.example.ts.net:8095/ws").toString(),
            )
        }

    private suspend fun connect(ma: ScriptedMaServer) {
        server.enqueue(MockResponse().withWebSocketUpgrade(ma))
        val connecting = io { api.connect(url, TOKEN) }
        ma.reply(ma.next(), ScriptedMaServer.AUTHENTICATED)
        connecting.await()
    }

    private fun runTest(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    /** Runs [block] off the test thread, outside the test's job, so an expected failure doesn't cancel the test. */
    private fun <T> io(block: suspend () -> T): Deferred<T> = calls.async { block() }

    private suspend inline fun <reified E : Throwable> failure(call: Deferred<*>): E {
        val error = runCatching { call.await() }.exceptionOrNull()
        if (error !is E) fail("expected ${E::class.simpleName}, got $error")
        return error as E
    }

    private fun logs(minPriority: Int): List<String> = ShadowLog.getLogs().filter { it.type >= minPriority }.map { it.msg }

    private fun JSONObject.toMap(): Map<String, Any?> =
        keys().asSequence().associateWith { key ->
            when (val value = get(key)) {
                is JSONArray -> List(value.length()) { value.get(it) }
                else -> value
            }
        }

    private companion object {
        const val TOKEN = "ma-test-token-0123456789"
    }
}
