package com.subtracks.data.musicassistant

import org.json.JSONArray
import org.json.JSONObject

// Models for the parts of MA's objects casting reads (schemas in ma-2.10.16-schemas.json). Parsing ignores unknown
// fields and gives missing ones a default, so a server upgrade that adds or drops fields doesn't break the client.

/** The `ServerInfoMessage` the server sends first, before `auth`. */
data class MaServerInfo(
    val serverId: String?,
    val serverVersion: String?,
    val schemaVersion: Int?,
    val minSupportedSchemaVersion: Int?,
    val name: String?,
)

/** Who the token belongs to, from the `auth` reply. */
data class MaUser(
    val userId: String?,
    val username: String?,
    val role: String?,
)

data class MaCurrentMedia(
    val uri: String?,
    val title: String?,
    val artist: String?,
    val album: String?,
    val durationSeconds: Double?,
    val queueItemId: String?,
    val imageUrl: String?,
)

data class MaPlayer(
    val playerId: String,
    val displayName: String = playerId,
    val provider: String? = null,
    val available: Boolean = true,
    val playbackState: MaPlaybackState = MaPlaybackState.Unknown,
    val volumeLevel: Int? = null,
    val volumeMuted: Boolean? = null,
    val volumeControl: String? = null,
    val muteControl: String? = null,
    val groupVolume: Int? = null,
    /** On a leader: itself and its members. Empty on a member and on a standalone player. */
    val groupMembers: List<String> = emptyList(),
    /** On a member: its leader. Lags the leader's [groupMembers] until the speaker has joined. */
    val syncedTo: String? = null,
    val canGroupWith: List<String> = emptyList(),
    val activeSource: String? = null,
    val supportedFeatures: Set<String> = emptySet(),
    val currentMedia: MaCurrentMedia? = null,
) {
    /** The queue to command for what this speaker plays. */
    val queueId: String get() = syncedTo ?: playerId

    val supportsVolume: Boolean get() = volumeControl != null && volumeControl != NO_CONTROL

    val supportsMute: Boolean get() = muteControl != null && muteControl != NO_CONTROL

    /** On another input (turntable, TV, BluOS app): MA's queue isn't what it plays. */
    val onOtherSource: Boolean get() = activeSource != null && activeSource != playerId

    private companion object {
        const val NO_CONTROL = "none"
    }
}

data class MaProviderMapping(
    val providerDomain: String?,
    val providerInstance: String?,
    val itemId: String?,
    val available: Boolean,
)

data class MaImage(
    val type: String?,
    val path: String?,
    val provider: String?,
)

/** A track, album or other media item, or an `ItemMapping` reference to one. */
data class MaMediaItem(
    val uri: String?,
    val itemId: String?,
    val provider: String?,
    val name: String?,
    val mediaType: String?,
    val providerMappings: List<MaProviderMapping> = emptyList(),
    val album: MaMediaItem? = null,
    val artistNames: List<String> = emptyList(),
    val durationSeconds: Double? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val images: List<MaImage> = emptyList(),
)

/** The copy MA streams; null until the item is buffered. */
data class MaStreamDetails(
    val provider: String?,
    val itemId: String?,
)

data class MaQueueItem(
    val queueItemId: String,
    val name: String? = null,
    val durationSeconds: Double? = null,
    val index: Int? = null,
    val available: Boolean = true,
    val image: MaImage? = null,
    val streamDetails: MaStreamDetails? = null,
    val mediaItem: MaMediaItem? = null,
)

data class MaPlayerQueue(
    val queueId: String,
    val displayName: String? = null,
    val active: Boolean = false,
    val available: Boolean = true,
    val state: MaPlaybackState = MaPlaybackState.Idle,
    /** The number of items. */
    val items: Int = 0,
    val currentIndex: Int? = null,
    val indexInBuffer: Int? = null,
    /** Seconds into the current item when [elapsedTimeLastUpdated] (the server's Unix time, seconds) was taken. */
    val elapsedTime: Double = 0.0,
    val elapsedTimeLastUpdated: Double? = null,
    val shuffleEnabled: Boolean = false,
    val repeatMode: MaRepeatMode = MaRepeatMode.Off,
    val currentItem: MaQueueItem? = null,
    val nextItem: MaQueueItem? = null,
)

/** The events casting needs; MA sends others, which are dropped. */
sealed interface MaEvent {
    data class PlayerUpdated(
        val player: MaPlayer,
    ) : MaEvent

    data class PlayerAdded(
        val player: MaPlayer,
    ) : MaEvent

    data class PlayerRemoved(
        val playerId: String,
    ) : MaEvent

    data class QueueUpdated(
        val queue: MaPlayerQueue,
    ) : MaEvent

    /** Items were added, removed or moved: re-read `player_queues/items`. */
    data class QueueItemsUpdated(
        val queueId: String,
    ) : MaEvent

    /** Sent only when the elapsed time jumps by more than 2 s (a seek or a correction). */
    data class QueueTimeUpdated(
        val queueId: String,
        val elapsedSeconds: Double,
    ) : MaEvent

    /** A progress report, every 30 s while playing. */
    data class MediaItemPlayed(
        val uri: String?,
        val secondsPlayed: Double?,
        val fullyPlayed: Boolean?,
    ) : MaEvent
}

internal object MaJson {
    fun serverInfo(json: JSONObject) =
        MaServerInfo(
            serverId = json.text("server_id"),
            serverVersion = json.text("server_version"),
            schemaVersion = json.int("schema_version"),
            minSupportedSchemaVersion = json.int("min_supported_schema_version"),
            name = json.text("name"),
        )

    fun user(json: JSONObject?): MaUser? =
        json?.let {
            MaUser(userId = it.text("user_id"), username = it.text("username"), role = it.text("role"))
        }

    fun player(json: JSONObject?): MaPlayer? {
        val id = json?.text("player_id") ?: return null
        return MaPlayer(
            playerId = id,
            displayName = json.text("display_name") ?: json.text("name") ?: id,
            provider = json.text("provider"),
            available = json.bool("available", true),
            playbackState = MaPlaybackState.of(json.text("playback_state") ?: json.text("state")),
            volumeLevel = json.int("volume_level"),
            volumeMuted = json.boolOrNull("volume_muted"),
            volumeControl = json.text("volume_control"),
            muteControl = json.text("mute_control"),
            groupVolume = json.int("group_volume"),
            groupMembers = json.strings("group_members"),
            syncedTo = json.text("synced_to"),
            canGroupWith = json.strings("can_group_with"),
            activeSource = json.text("active_source"),
            supportedFeatures = json.strings("supported_features").toSet(),
            currentMedia = currentMedia(json.optJSONObject("current_media")),
        )
    }

    private fun currentMedia(json: JSONObject?): MaCurrentMedia? =
        json?.let {
            MaCurrentMedia(
                uri = it.text("uri"),
                title = it.text("title"),
                artist = it.text("artist"),
                album = it.text("album"),
                durationSeconds = it.double("duration"),
                queueItemId = it.text("queue_item_id"),
                imageUrl = it.text("image_url"),
            )
        }

    fun queue(json: JSONObject?): MaPlayerQueue? {
        val id = json?.text("queue_id") ?: return null
        return MaPlayerQueue(
            queueId = id,
            displayName = json.text("display_name"),
            active = json.bool("active", false),
            available = json.bool("available", true),
            state = MaPlaybackState.of(json.text("state") ?: MaPlaybackState.Idle.wire),
            items = json.int("items") ?: 0,
            currentIndex = json.int("current_index"),
            indexInBuffer = json.int("index_in_buffer"),
            elapsedTime = json.double("elapsed_time") ?: 0.0,
            elapsedTimeLastUpdated = json.double("elapsed_time_last_updated"),
            shuffleEnabled = json.bool("shuffle_enabled", false),
            repeatMode = MaRepeatMode.of(json.text("repeat_mode") ?: MaRepeatMode.Off.wire),
            currentItem = queueItem(json.optJSONObject("current_item")),
            nextItem = queueItem(json.optJSONObject("next_item")),
        )
    }

    fun queueItem(json: JSONObject?): MaQueueItem? {
        val id = json?.text("queue_item_id") ?: return null
        return MaQueueItem(
            queueItemId = id,
            name = json.text("name"),
            durationSeconds = json.double("duration"),
            index = json.int("index"),
            available = json.bool("available", true),
            image = image(json.optJSONObject("image")),
            streamDetails =
                json.optJSONObject("streamdetails")?.let {
                    MaStreamDetails(provider = it.text("provider"), itemId = it.text("item_id"))
                },
            mediaItem = mediaItem(json.optJSONObject("media_item")),
        )
    }

    fun mediaItem(json: JSONObject?): MaMediaItem? =
        json?.let {
            MaMediaItem(
                uri = it.text("uri"),
                itemId = it.text("item_id"),
                provider = it.text("provider"),
                name = it.text("name"),
                mediaType = it.text("media_type"),
                providerMappings = it.objects("provider_mappings").map(::providerMapping),
                album = mediaItem(it.optJSONObject("album")),
                artistNames = it.objects("artists").mapNotNull { artist -> artist.text("name") },
                durationSeconds = it.double("duration"),
                trackNumber = it.int("track_number"),
                discNumber = it.int("disc_number"),
                images =
                    it
                        .optJSONObject("metadata")
                        ?.objects("images")
                        .orEmpty()
                        .mapNotNull(::image),
            )
        }

    private fun providerMapping(json: JSONObject) =
        MaProviderMapping(
            providerDomain = json.text("provider_domain"),
            providerInstance = json.text("provider_instance"),
            itemId = json.text("item_id"),
            available = json.bool("available", true),
        )

    private fun image(json: JSONObject?): MaImage? =
        json?.let { MaImage(type = it.text("type"), path = it.text("path"), provider = it.text("provider")) }

    /** An event message (no `message_id`), or null for events casting doesn't use or can't read. */
    fun event(json: JSONObject): MaEvent? {
        val objectId = json.text("object_id")
        return when (json.text("event")) {
            "player_updated" -> player(json.optJSONObject("data"))?.let(MaEvent::PlayerUpdated)
            "player_added" -> player(json.optJSONObject("data"))?.let(MaEvent::PlayerAdded)
            "player_removed" -> objectId?.let(MaEvent::PlayerRemoved)
            "queue_updated" -> queue(json.optJSONObject("data"))?.let(MaEvent::QueueUpdated)
            "queue_items_updated" -> (objectId ?: json.optJSONObject("data")?.text("queue_id"))?.let(MaEvent::QueueItemsUpdated)
            "queue_time_updated" -> objectId?.let { id -> json.double("data")?.let { MaEvent.QueueTimeUpdated(id, it) } }
            "media_item_played" -> mediaItemPlayed(objectId, json.optJSONObject("data"))
            else -> null
        }
    }

    private fun mediaItemPlayed(
        objectId: String?,
        data: JSONObject?,
    ) = MaEvent.MediaItemPlayed(
        uri = data?.text("uri") ?: objectId,
        secondsPlayed = data?.double("seconds_played"),
        fullyPlayed = data?.boolOrNull("fully_played"),
    )
}

// org.json's optString turns a JSON null into "null"; these treat null and missing alike.
private fun JSONObject.text(key: String): String? = if (isNull(key)) null else opt(key)?.toString()

private fun JSONObject.int(key: String): Int? = (opt(key) as? Number)?.toInt()

private fun JSONObject.double(key: String): Double? = (opt(key) as? Number)?.toDouble()

private fun JSONObject.bool(
    key: String,
    default: Boolean,
): Boolean = boolOrNull(key) ?: default

private fun JSONObject.boolOrNull(key: String): Boolean? = opt(key) as? Boolean

private fun JSONObject.strings(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    return List(array.length()) { array.opt(it) }.filterIsInstance<String>()
}

private fun JSONObject.objects(key: String): List<JSONObject> = optJSONArray(key).objects()

internal fun JSONArray?.objects(): List<JSONObject> {
    if (this == null) return emptyList()
    return List(length()) { optJSONObject(it) }.filterNotNull()
}
