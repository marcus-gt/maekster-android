package com.subtracks.data.musicassistant

import com.subtracks.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * [MusicAssistantApi] over one OkHttp WebSocket. Replies are routed to their caller by `message_id` while events
 * interleave on the same socket. The token is sent only in the `auth` command and registered as a log secret.
 */
class OkHttpMusicAssistantApi(
    private val http: OkHttpClient = defaultClient(),
    private val commandTimeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MS,
) : MusicAssistantApi {
    private val state = MutableStateFlow<MaConnectionState>(MaConnectionState.Disconnected())
    override val connection: StateFlow<MaConnectionState> = state.asStateFlow()

    // Every queue_updated and player_updated carries the whole object, so an old one may be dropped under load
    // rather than blocking OkHttp's reader thread.
    private val eventFlow = MutableSharedFlow<MaEvent>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: SharedFlow<MaEvent> = eventFlow.asSharedFlow()

    private val lock = Any()

    @Volatile
    private var session: Session? = null

    override suspend fun connect(
        url: String,
        token: String,
    ): MaConnectionState.Connected {
        val address = socketUrl(url) ?: throw MusicAssistantException.InvalidAddress()
        Log.setSecrets(SECRET_GROUP, listOf(token))
        val current =
            synchronized(lock) {
                val previous = session
                session = null
                previous?.close()
                Session().also {
                    session = it
                    state.value = MaConnectionState.Connecting
                }
            }
        try {
            current.open(address)
            val server =
                try {
                    withTimeout(commandTimeoutMillis) { current.serverInfo.await() }
                } catch (_: TimeoutCancellationException) {
                    throw MusicAssistantException.Timeout(AUTH)
                }
            if (server.schemaVersion != MusicAssistantApi.EXPECTED_SCHEMA_VERSION) {
                Log.w(
                    TAG,
                    "server schema ${server.schemaVersion} (MA ${server.serverVersion}), written for " +
                        "${MusicAssistantApi.EXPECTED_SCHEMA_VERSION}; the cast spec may be stale",
                )
            }
            val reply =
                try {
                    current.send(AUTH, JSONObject().put("token", token)) as? JSONObject
                } catch (refused: MusicAssistantException.Command) {
                    throw authFailed(current, refused.code, refused.details)
                }
            if (reply?.optBoolean("authenticated") != true) throw authFailed(current, null, null)
            val connected = MaConnectionState.Connected(server, MaJson.user(reply.optJSONObject("user")))
            synchronized(lock) {
                if (session !== current) throw MusicAssistantException.Disconnected()
                state.value = connected
            }
            Log.i(TAG, "connected to MA ${server.serverVersion} (schema ${server.schemaVersion})")
            return connected
        } catch (failure: Throwable) {
            synchronized(lock) {
                if (session === current) {
                    if (state.value !is MaConnectionState.AuthFailed) {
                        state.value = MaConnectionState.Disconnected(failure as? MusicAssistantException)
                    }
                    session = null
                }
            }
            current.close()
            if (failure is CancellationException) throw failure
            if (failure is MusicAssistantException) throw failure
            throw MusicAssistantException.Disconnected(failure)
        }
    }

    private fun authFailed(
        current: Session,
        code: Int?,
        details: String?,
    ): MusicAssistantException.AuthFailed {
        Log.w(TAG, "auth refused: error $code: $details")
        synchronized(lock) {
            if (session === current) state.value = MaConnectionState.AuthFailed(code, details)
        }
        return MusicAssistantException.AuthFailed(code, details)
    }

    override fun disconnect() {
        val closing =
            synchronized(lock) {
                session.also {
                    session = null
                    state.value = MaConnectionState.Disconnected()
                }
            }
        closing?.close()
    }

    private suspend fun command(
        name: String,
        args: JSONObject? = null,
    ): Any? {
        val current = session
        if (current == null || state.value !is MaConnectionState.Connected) throw MusicAssistantException.Disconnected()
        return current.send(name, args)
    }

    private suspend fun objectCommand(
        name: String,
        args: JSONObject? = null,
    ): JSONObject = command(name, args) as? JSONObject ?: throw MusicAssistantException.Protocol("$name: expected an object")

    private suspend fun arrayCommand(
        name: String,
        args: JSONObject? = null,
    ): JSONArray = command(name, args) as? JSONArray ?: throw MusicAssistantException.Protocol("$name: expected a list")

    override suspend fun ping() {
        command("info")
    }

    override suspend fun players(): List<MaPlayer> = arrayCommand("players/all").objects().mapNotNull(MaJson::player)

    override suspend fun player(playerId: String): MaPlayer =
        MaJson.player(objectCommand("players/get", args("player_id" to playerId)))
            ?: throw MusicAssistantException.Protocol("players/get: no player_id")

    override suspend fun itemByUri(uri: String): MaMediaItem =
        MaJson.mediaItem(objectCommand("music/item_by_uri", args("uri" to uri)))
            ?: throw MusicAssistantException.Protocol("music/item_by_uri: no item")

    override suspend fun playMedia(
        queueId: String,
        media: List<String>,
        option: MaQueueOption,
        startItem: String?,
        shuffle: Boolean?,
    ) {
        require(media.isNotEmpty()) { "Nothing to play" }
        val args =
            args(
                "queue_id" to queueId,
                "media" to (media.singleOrNull() ?: JSONArray(media)),
                "option" to option.wire,
                "start_item" to startItem,
                "shuffle" to shuffle,
            )
        command("player_queues/play_media", args)
    }

    override suspend fun playPause(queueId: String) {
        command("player_queues/play_pause", args("queue_id" to queueId))
    }

    override suspend fun pause(queueId: String) {
        command("player_queues/pause", args("queue_id" to queueId))
    }

    override suspend fun resume(queueId: String) {
        command("player_queues/resume", args("queue_id" to queueId))
    }

    override suspend fun stop(queueId: String) {
        command("player_queues/stop", args("queue_id" to queueId))
    }

    override suspend fun next(queueId: String) {
        command("player_queues/next", args("queue_id" to queueId))
    }

    override suspend fun previous(queueId: String) {
        command("player_queues/previous", args("queue_id" to queueId))
    }

    override suspend fun seek(
        queueId: String,
        positionSeconds: Int,
    ) {
        command("player_queues/seek", args("queue_id" to queueId, "position" to positionSeconds.coerceAtLeast(0)))
    }

    override suspend fun playIndex(
        queueId: String,
        index: Int,
        seekPositionSeconds: Int?,
    ) {
        command("player_queues/play_index", args("queue_id" to queueId, "index" to index, "seek_position" to seekPositionSeconds))
    }

    override suspend fun playItem(
        queueId: String,
        queueItemId: String,
        seekPositionSeconds: Int?,
    ) {
        command("player_queues/play_index", args("queue_id" to queueId, "index" to queueItemId, "seek_position" to seekPositionSeconds))
    }

    override suspend fun setShuffle(
        queueId: String,
        enabled: Boolean,
    ) {
        command("player_queues/shuffle", args("queue_id" to queueId, "shuffle_enabled" to enabled))
    }

    override suspend fun setRepeat(
        queueId: String,
        mode: MaRepeatMode,
    ) {
        require(mode != MaRepeatMode.Unknown) { "Unknown is not a repeat mode to set" }
        command("player_queues/repeat", args("queue_id" to queueId, "repeat_mode" to mode.wire))
    }

    override suspend fun deleteItem(
        queueId: String,
        queueItemId: String,
    ) {
        command("player_queues/delete_item", args("queue_id" to queueId, "item_id_or_index" to queueItemId))
    }

    override suspend fun moveItem(
        queueId: String,
        queueItemId: String,
        posShift: Int,
    ) {
        command("player_queues/move_item", args("queue_id" to queueId, "queue_item_id" to queueItemId, "pos_shift" to posShift))
    }

    override suspend fun clear(queueId: String) {
        command("player_queues/clear", args("queue_id" to queueId))
    }

    override suspend fun queue(queueId: String): MaPlayerQueue =
        MaJson.queue(objectCommand("player_queues/get", args("queue_id" to queueId)))
            ?: throw MusicAssistantException.Protocol("player_queues/get: no queue_id")

    override suspend fun queueItems(
        queueId: String,
        limit: Int,
        offset: Int,
    ): List<MaQueueItem> =
        arrayCommand("player_queues/items", args("queue_id" to queueId, "limit" to limit, "offset" to offset))
            .objects()
            .mapNotNull(MaJson::queueItem)

    override suspend fun activeQueue(playerId: String): MaPlayerQueue =
        MaJson.queue(objectCommand("player_queues/get_active_queue", args("player_id" to playerId)))
            ?: throw MusicAssistantException.Protocol("player_queues/get_active_queue: no queue_id")

    override suspend fun setMembers(
        targetPlayer: String,
        add: List<String>,
        remove: List<String>,
    ) {
        val args =
            args(
                "target_player" to targetPlayer,
                "player_ids_to_add" to add.takeIf { it.isNotEmpty() }?.let(::JSONArray),
                "player_ids_to_remove" to remove.takeIf { it.isNotEmpty() }?.let(::JSONArray),
            )
        command("players/cmd/set_members", args)
    }

    override suspend fun groupMany(
        targetPlayer: String,
        childPlayerIds: List<String>,
    ) {
        command("players/cmd/group_many", args("target_player" to targetPlayer, "child_player_ids" to JSONArray(childPlayerIds)))
    }

    override suspend fun ungroup(playerId: String) {
        command("players/cmd/ungroup", args("player_id" to playerId))
    }

    override suspend fun ungroupMany(playerIds: List<String>) {
        command("players/cmd/ungroup_many", args("player_ids" to JSONArray(playerIds)))
    }

    override suspend fun setVolume(
        playerId: String,
        level: Int,
    ) {
        require(level in VOLUME_RANGE) { "Volume $level is outside $VOLUME_RANGE" }
        command("players/cmd/volume_set", args("player_id" to playerId, "volume_level" to level))
    }

    override suspend fun setMuted(
        playerId: String,
        muted: Boolean,
    ) {
        command("players/cmd/volume_mute", args("player_id" to playerId, "muted" to muted))
    }

    override suspend fun setGroupVolume(
        leaderId: String,
        level: Int,
    ) {
        require(level in VOLUME_RANGE) { "Volume $level is outside $VOLUME_RANGE" }
        command("players/cmd/group_volume", args("player_id" to leaderId, "volume_level" to level))
    }

    override suspend fun groupVolumeUp(leaderId: String) {
        command("players/cmd/group_volume_up", args("player_id" to leaderId))
    }

    override suspend fun groupVolumeDown(leaderId: String) {
        command("players/cmd/group_volume_down", args("player_id" to leaderId))
    }

    override suspend fun transfer(
        sourceQueueId: String,
        targetQueueId: String,
        autoPlay: Boolean,
    ) {
        command(
            "player_queues/transfer",
            args("source_queue_id" to sourceQueueId, "target_queue_id" to targetQueueId, "auto_play" to autoPlay),
        )
    }

    /** One socket: its pending commands and the server info it opened with. */
    private inner class Session : WebSocketListener() {
        val serverInfo = CompletableDeferred<MaServerInfo>()
        private val pending = ConcurrentHashMap<String, PendingCommand>()
        private val ids = AtomicLong()

        @Volatile
        private var socket: WebSocket? = null

        @Volatile
        private var ended = false

        fun open(url: HttpUrl) {
            socket = http.newWebSocket(Request.Builder().url(url).build(), this)
        }

        suspend fun send(
            command: String,
            args: JSONObject?,
        ): Any? {
            val id = ids.incrementAndGet().toString()
            val call = PendingCommand(command)
            pending[id] = call
            try {
                val message = JSONObject().put("message_id", id).put("command", command)
                if (args != null) message.put("args", args)
                if (ended || socket?.send(message.toString()) != true) throw MusicAssistantException.Disconnected()
                Log.v(TAG, "-> $command #$id")
                return try {
                    withTimeout(commandTimeoutMillis) { call.result.await() }
                } catch (_: TimeoutCancellationException) {
                    Log.w(TAG, "$command #$id timed out")
                    throw MusicAssistantException.Timeout(command)
                }
            } finally {
                pending.remove(id)
            }
        }

        fun close() {
            socket?.close(NORMAL_CLOSURE, null)
            end(null)
        }

        override fun onMessage(
            webSocket: WebSocket,
            text: String,
        ) {
            val json =
                try {
                    JSONObject(text)
                } catch (failure: JSONException) {
                    Log.w(TAG, "unreadable message", failure)
                    return
                }
            if (!serverInfo.isCompleted) {
                serverInfo.complete(MaJson.serverInfo(json))
                return
            }
            val id = if (json.isNull("message_id")) null else json.optString("message_id")
            if (id == null) {
                MaJson.event(json)?.let(eventFlow::tryEmit)
                return
            }
            val call = pending[id] ?: return
            when {
                json.has("error_code") -> {
                    val code = json.optInt("error_code")
                    val details = if (json.isNull("details")) null else json.optString("details")
                    if (call.command != AUTH) Log.w(TAG, "${call.command} #$id failed: error $code: $details")
                    call.result.completeExceptionally(MusicAssistantException.Command(call.command, code, details))
                }

                json.optBoolean("partial") -> {
                    json.optJSONArray("result")?.let { chunk -> repeat(chunk.length()) { call.chunks += chunk.opt(it) } }
                }

                else -> {
                    call.result.complete(call.merge(if (json.isNull("result")) null else json.opt("result")))
                }
            }
        }

        override fun onClosing(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) {
            webSocket.close(NORMAL_CLOSURE, null)
            end(null)
        }

        override fun onClosed(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) = end(null)

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?,
        ) {
            if (!ended) Log.w(TAG, "connection failed", t)
            end(t)
        }

        private fun end(cause: Throwable?) {
            if (ended) return
            ended = true
            val lost = MusicAssistantException.Disconnected(cause)
            serverInfo.completeExceptionally(lost)
            pending.values.forEach { it.result.completeExceptionally(lost) }
            synchronized(lock) {
                if (session === this) {
                    session = null
                    if (state.value !is MaConnectionState.AuthFailed) state.value = MaConnectionState.Disconnected(lost)
                }
            }
        }
    }

    private class PendingCommand(
        val command: String,
    ) {
        val result = CompletableDeferred<Any?>()

        // Only touched on OkHttp's reader thread.
        val chunks = mutableListOf<Any?>()

        /** A final list joins the `partial` chunks before it; MA sends the last part without `partial`. */
        fun merge(last: Any?): Any? {
            if (chunks.isEmpty()) return last
            val all = JSONArray(chunks)
            if (last is JSONArray) repeat(last.length()) { all.put(last.opt(it)) }
            return all
        }
    }

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MS = 15_000L
        const val PING_INTERVAL_SECONDS = 30L
        private const val EVENT_BUFFER = 256
        private const val NORMAL_CLOSURE = 1000
        private const val AUTH = "auth"
        private const val TAG = "musicassistant"
        private const val SECRET_GROUP = "musicassistant"
        private val VOLUME_RANGE = 0..100

        /** Pings keep the socket alive and notice a dead one: Tailscale drops connections on network changes. */
        fun defaultClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
                .build()

        /** `ws`/`wss` or `http`/`https`, as OkHttp's request URL (it maps `ws` to `http`); null if unusable. */
        fun socketUrl(url: String): HttpUrl? {
            val trimmed = url.trim()
            val http =
                when {
                    trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.substring(6)
                    trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.substring(5)
                    else -> trimmed
                }
            return http.toHttpUrlOrNull()
        }

        private fun args(vararg pairs: Pair<String, Any?>): JSONObject =
            JSONObject().apply { pairs.forEach { (key, value) -> if (value != null) put(key, value) } }
    }
}
