package com.subtracks.data.musicassistant

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

/** Where the one Music Assistant connection stands. */
sealed interface MaConnectionState {
    /** Not connected; [cause] says why when the connection was lost rather than closed on purpose. */
    data class Disconnected(
        val cause: MusicAssistantException? = null,
    ) : MaConnectionState

    data object Connecting : MaConnectionState

    data class Connected(
        val server: MaServerInfo,
        val user: MaUser?,
    ) : MaConnectionState

    /** The server refused the token. Not retried: casting needs a new token. */
    data class AuthFailed(
        val code: Int?,
        val details: String?,
    ) : MaConnectionState
}

/**
 * A Music Assistant failure. Messages never include the token.
 */
sealed class MusicAssistantException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {
    class InvalidAddress : MusicAssistantException("Invalid Music Assistant address")

    /** The server answered `auth` with an error, or without `authenticated: true`. */
    class AuthFailed(
        val code: Int?,
        val details: String?,
    ) : MusicAssistantException("Music Assistant refused the token (error $code)")

    /** The socket is closed, failed, or was never opened. */
    class Disconnected(
        cause: Throwable? = null,
    ) : MusicAssistantException("Not connected to Music Assistant", cause)

    class Timeout(
        val command: String,
    ) : MusicAssistantException("Music Assistant did not answer $command in time")

    /** An `error_code` reply to [command]. */
    class Command(
        val command: String,
        val code: Int,
        val details: String?,
    ) : MusicAssistantException("Music Assistant error $code for $command: $details")

    /** A reply that isn't what the command returns. */
    class Protocol(
        message: String,
        cause: Throwable? = null,
    ) : MusicAssistantException(message, cause)
}

/** Where `player_queues/play_media` puts the new items (MA's `QueueOption`). Always sent explicitly. */
enum class MaQueueOption(
    val wire: String,
) {
    /** Insert at the current position and start playing; the rest of the queue stays after it. */
    Play("play"),

    /** Clear the queue and play from index 0. */
    Replace("replace"),

    /** Insert after the current or buffered item. */
    Next("next"),

    /** Replace everything after the current or buffered item. */
    ReplaceNext("replace_next"),

    /** Append. */
    Add("add"),
}

enum class MaRepeatMode(
    val wire: String,
) {
    Off("off"),
    One("one"),
    All("all"),
    Unknown("unknown"),
    ;

    companion object {
        fun of(wire: String?): MaRepeatMode = entries.firstOrNull { it.wire == wire } ?: Unknown
    }
}

enum class MaPlaybackState(
    val wire: String,
) {
    Idle("idle"),
    Paused("paused"),
    Playing("playing"),
    Unknown("unknown"),
    ;

    companion object {
        fun of(wire: String?): MaPlaybackState = entries.firstOrNull { it.wire == wire } ?: Unknown
    }
}

/**
 * Music Assistant's WebSocket API, as far as casting needs it (`docs/references/music-assistant/CAST_API.md`, MA
 * 2.10.16). One connection; replies and [events] share it. Commands throw [MusicAssistantException]; any command
 * before [connect] succeeds throws [MusicAssistantException.Disconnected]. Positions and durations are seconds.
 *
 * A queue id is a player id; to command what a speaker is playing use `player.synced_to ?: player.player_id`.
 */
interface MusicAssistantApi {
    val connection: StateFlow<MaConnectionState>

    /** Every event the server pushes after `auth`; there is no subscribe, and missed events are not replayed. */
    val events: Flow<MaEvent>

    /** Opens the socket to [url] (`wss://host:8095/ws`), waits for the server info, then authenticates with [token]. */
    suspend fun connect(
        url: String,
        token: String,
    ): MaConnectionState.Connected

    fun disconnect()

    /** A cheap round trip (`info`) that proves the socket still answers; callers bound it with their own timeout. */
    suspend fun ping()

    // Players

    suspend fun players(): List<MaPlayer>

    suspend fun player(playerId: String): MaPlayer

    // Playing

    /** MA's own item for [uri]; its `uri` is what [playMedia]'s `startItem` needs. */
    suspend fun itemByUri(uri: String): MaMediaItem

    /**
     * Plays [media] (one or more URIs such as `opensubsonic://album/<id>`) on [queueId]. [startItem] must be MA's URI
     * from [itemByUri], and drops the tracks before it.
     */
    suspend fun playMedia(
        queueId: String,
        media: List<String>,
        option: MaQueueOption,
        startItem: String? = null,
        shuffle: Boolean? = null,
    )

    // Transport

    suspend fun playPause(queueId: String)

    suspend fun pause(queueId: String)

    suspend fun resume(queueId: String)

    suspend fun stop(queueId: String)

    suspend fun next(queueId: String)

    suspend fun previous(queueId: String)

    suspend fun seek(
        queueId: String,
        positionSeconds: Int,
    )

    suspend fun playIndex(
        queueId: String,
        index: Int,
        seekPositionSeconds: Int? = null,
    )

    /** Like [playIndex] by `queue_item_id`, which doesn't shift when items move. */
    suspend fun playItem(
        queueId: String,
        queueItemId: String,
        seekPositionSeconds: Int? = null,
    )

    suspend fun setShuffle(
        queueId: String,
        enabled: Boolean,
    )

    suspend fun setRepeat(
        queueId: String,
        mode: MaRepeatMode,
    )

    suspend fun deleteItem(
        queueId: String,
        queueItemId: String,
    )

    suspend fun moveItem(
        queueId: String,
        queueItemId: String,
        posShift: Int,
    )

    suspend fun clear(queueId: String)

    // Reading the queue

    suspend fun queue(queueId: String): MaPlayerQueue

    suspend fun queueItems(
        queueId: String,
        limit: Int,
        offset: Int,
    ): List<MaQueueItem>

    /** The queue [playerId] plays. Right after a group change a member can still answer with its own empty queue. */
    suspend fun activeQueue(playerId: String): MaPlayerQueue

    // Grouping

    suspend fun setMembers(
        targetPlayer: String,
        add: List<String> = emptyList(),
        remove: List<String> = emptyList(),
    )

    suspend fun groupMany(
        targetPlayer: String,
        childPlayerIds: List<String>,
    )

    suspend fun ungroup(playerId: String)

    suspend fun ungroupMany(playerIds: List<String>)

    // Volume, 0 to 100

    suspend fun setVolume(
        playerId: String,
        level: Int,
    )

    suspend fun setMuted(
        playerId: String,
        muted: Boolean,
    )

    suspend fun setGroupVolume(
        leaderId: String,
        level: Int,
    )

    suspend fun groupVolumeUp(leaderId: String)

    suspend fun groupVolumeDown(leaderId: String)

    // Moving the queue

    /** Moves the whole queue and position to [targetQueueId]; the source keeps its group. */
    suspend fun transfer(
        sourceQueueId: String,
        targetQueueId: String,
        autoPlay: Boolean = true,
    )

    companion object {
        /** The schema this client was written against (MA 2.10.16). */
        const val EXPECTED_SCHEMA_VERSION = 65
    }
}
