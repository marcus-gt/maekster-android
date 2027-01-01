package com.subtracks.data.musicassistant

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * An in-memory Music Assistant with the live behaviour `CAST_API.md` records: one queue per player, a member's
 * `synced_to` lagging its leader after a group change (until [settleGroupChanges]), `start_item` needing MA's URI and
 * dropping the tracks before it, leadership passing on when a leader leaves, a transfer leaving the source's group,
 * and group volume scaling from a snapshot. Not thread-safe: call it from one coroutine at a time.
 *
 * Navidrome tracks are `opensubsonic://track/<id>`; albums need their track ids in [albums]. MA's URI for a track is
 * `library://track/<navidrome id>` (see [itemByUri]).
 */
class FakeMusicAssistantApi(
    speakers: List<MaPlayer> = defaultSpeakers(),
    var validToken: String = TOKEN,
) : MusicAssistantApi {
    private val state = MutableStateFlow<MaConnectionState>(MaConnectionState.Disconnected())
    override val connection: StateFlow<MaConnectionState> = state.asStateFlow()

    private val eventFlow = MutableSharedFlow<MaEvent>(extraBufferCapacity = 1024)
    override val events: SharedFlow<MaEvent> = eventFlow.asSharedFlow()

    private val players = LinkedHashMap<String, MaPlayer>().apply { speakers.forEach { put(it.playerId, it) } }
    private val queues = HashMap<String, FakeQueue>()
    private val pendingSync = LinkedHashMap<String, String?>()
    private val volumeSnapshots = HashMap<String, Map<String, Int>>()
    private var nextQueueItemId = 1

    /** Every command, as `name arg…`, in order. */
    val commands = mutableListOf<String>()

    /** Thrown by the next commands, one each. */
    val failNext = ArrayDeque<MusicAssistantException>()

    /** Album id → its Navidrome track ids, in order. */
    val albums = mutableMapOf<String, List<String>>()

    var serverInfo = MaServerInfo("fake-server", "2.10.16", MusicAssistantApi.EXPECTED_SCHEMA_VERSION, 28, "Fake MA")

    /** The server's clock (Unix seconds) stamped on every queue as `elapsed_time_last_updated`. */
    var serverNowSeconds = 1_800_000_000.0

    /** Apply every `synced_to` change at once instead of waiting for [settleGroupChanges]. */
    var settleGroupsImmediately = false

    val hasUnsettledGroupChanges: Boolean get() = pendingSync.isNotEmpty()

    override suspend fun connect(
        url: String,
        token: String,
    ): MaConnectionState.Connected {
        if (url.isBlank()) throw MusicAssistantException.InvalidAddress()
        state.value = MaConnectionState.Connecting
        if (token != validToken) {
            state.value = MaConnectionState.AuthFailed(AUTH_ERROR_CODE, "Invalid token")
            throw MusicAssistantException.AuthFailed(AUTH_ERROR_CODE, "Invalid token")
        }
        return MaConnectionState.Connected(serverInfo, MaUser("fake-user", "maekster", "user")).also { state.value = it }
    }

    override fun disconnect() {
        state.value = MaConnectionState.Disconnected()
    }

    /** The socket looks open but nothing comes back, as a half-open TCP connection after a long sleep. */
    var unresponsive = false

    override suspend fun ping() {
        command("info")
        if (unresponsive) awaitCancellation()
    }

    /** The socket drops, as when Tailscale changes networks. */
    fun dropConnection() {
        state.value = MaConnectionState.Disconnected(MusicAssistantException.Disconnected())
    }

    /** Every member's `synced_to` catches up with its leader, as BluOS confirms the joins and leaves. */
    fun settleGroupChanges() {
        val changes = pendingSync.toMap()
        pendingSync.clear()
        changes.forEach { (member, leader) -> updatePlayer(member) { it.copy(syncedTo = leader) } }
    }

    /** Changes a player as the server would (another input selected, the speaker going offline) and sends the event. */
    fun updatePlayer(
        playerId: String,
        change: (MaPlayer) -> MaPlayer,
    ) {
        val updated = change(requirePlayer(playerId))
        players[playerId] = updated
        eventFlow.tryEmit(MaEvent.PlayerUpdated(updated))
    }

    /**
     * The speaker switches to its own input (a TV) the way MA reports it: the queue goes idle but keeps its items,
     * and the player reads "playing" with the input as its source and media.
     */
    fun switchToInput(
        playerId: String,
        source: String,
        media: MaCurrentMedia,
    ) {
        queueOf(playerId).state = MaPlaybackState.Idle
        queueChanged(playerId)
        updatePlayer(playerId) { it.copy(playbackState = MaPlaybackState.Playing, activeSource = source, currentMedia = media) }
    }

    fun addPlayer(player: MaPlayer) {
        players[player.playerId] = player
        eventFlow.tryEmit(MaEvent.PlayerAdded(player))
    }

    fun removePlayer(playerId: String) {
        players.remove(playerId)
        eventFlow.tryEmit(MaEvent.PlayerRemoved(playerId))
    }

    override suspend fun players(): List<MaPlayer> {
        command("players/all")
        return players.values.toList()
    }

    override suspend fun player(playerId: String): MaPlayer {
        command("players/get", playerId)
        return requirePlayer(playerId)
    }

    override suspend fun itemByUri(uri: String): MaMediaItem {
        command("music/item_by_uri", uri)
        trackId(uri)?.let { return track(it) }
        albumId(uri)?.let { return MaMediaItem("library://album/$it", it, "library", it, "album") }
        throw notFound("music/item_by_uri", uri)
    }

    override suspend fun playMedia(
        queueId: String,
        media: List<String>,
        option: MaQueueOption,
        startItem: String?,
        shuffle: Boolean?,
    ) {
        command("player_queues/play_media", queueId, media.joinToString(","), option.wire, startItem, shuffle)
        var tracks = media.flatMap { uri -> trackId(uri)?.let(::listOf) ?: albumId(uri)?.let { albums[it] } ?: emptyList() }
        if (startItem != null) tracks = tracks.dropWhile { libraryUri(it) != startItem }
        if (tracks.isEmpty()) {
            throw MusicAssistantException.Command(
                "player_queues/play_media",
                NOTHING_TO_PLAY,
                "There is nothing to play here.",
            )
        }
        if (shuffle == true) tracks = tracks.shuffled(Random(0))
        val items = tracks.map(::queueItem)
        val queue = queueOf(queueId)
        val current = queue.currentIndex
        val start: Boolean
        when {
            current == null || queue.items.isEmpty() || option == MaQueueOption.Replace -> {
                queue.items.clear()
                queue.items += items
                queue.currentIndex = 0
                start = true
            }

            option == MaQueueOption.Play -> {
                queue.items.addAll(current + 1, items)
                queue.currentIndex = current + 1
                start = true
            }

            option == MaQueueOption.Next -> {
                queue.items.addAll(current + 1, items)
                start = false
            }

            option == MaQueueOption.ReplaceNext -> {
                while (queue.items.size > current + 1) queue.items.removeAt(queue.items.lastIndex)
                queue.items += items
                start = false
            }

            else -> {
                queue.items += items
                start = false
            }
        }
        if (start) {
            queue.elapsed = 0.0
            queue.state = MaPlaybackState.Playing
            updatePlayer(queueId) { it.copy(activeSource = queueId) }
        }
        if (shuffle != null) queue.shuffle = shuffle
        queueChanged(queueId, itemsChanged = true)
    }

    override suspend fun playPause(queueId: String) {
        command("player_queues/play_pause", queueId)
        val queue = queueOf(queueId)
        if (queue.items.isEmpty()) return
        queue.state = if (queue.state == MaPlaybackState.Playing) MaPlaybackState.Paused else MaPlaybackState.Playing
        queueChanged(queueId)
    }

    override suspend fun pause(queueId: String) {
        command("player_queues/pause", queueId)
        // CAST_API.md: a pause on a speaker that is on an input may answer with an error.
        if (requirePlayer(queueId).onOtherSource) {
            throw MusicAssistantException.Command("player_queues/pause", PLAYER_ON_INPUT, "The player is on another source.")
        }
        val queue = queueOf(queueId)
        if (queue.state == MaPlaybackState.Playing) queue.state = MaPlaybackState.Paused
        queueChanged(queueId)
    }

    override suspend fun resume(queueId: String) {
        command("player_queues/resume", queueId)
        val queue = queueOf(queueId)
        if (queue.items.isNotEmpty()) queue.state = MaPlaybackState.Playing
        queueChanged(queueId)
    }

    override suspend fun stop(queueId: String) {
        command("player_queues/stop", queueId)
        val queue = queueOf(queueId)
        queue.state = MaPlaybackState.Idle
        queue.elapsed = 0.0
        queueChanged(queueId)
    }

    override suspend fun next(queueId: String) {
        command("player_queues/next", queueId)
        val queue = queueOf(queueId)
        val current = queue.currentIndex ?: return
        when {
            current + 1 < queue.items.size -> queue.currentIndex = current + 1
            queue.repeat == MaRepeatMode.All -> queue.currentIndex = 0
            else -> queue.state = MaPlaybackState.Idle
        }
        queue.elapsed = 0.0
        queueChanged(queueId)
    }

    override suspend fun previous(queueId: String) {
        command("player_queues/previous", queueId)
        val queue = queueOf(queueId)
        val current = queue.currentIndex ?: return
        queue.currentIndex = (current - 1).coerceAtLeast(0)
        queue.elapsed = 0.0
        queueChanged(queueId)
    }

    override suspend fun seek(
        queueId: String,
        positionSeconds: Int,
    ) {
        command("player_queues/seek", queueId, positionSeconds)
        val queue = queueOf(queueId)
        queue.elapsed = positionSeconds.toDouble()
        eventFlow.tryEmit(MaEvent.QueueTimeUpdated(queueId, queue.elapsed))
        queueChanged(queueId)
    }

    override suspend fun playIndex(
        queueId: String,
        index: Int,
        seekPositionSeconds: Int?,
    ) {
        command("player_queues/play_index", queueId, index, seekPositionSeconds)
        jump(queueId, index, seekPositionSeconds)
    }

    override suspend fun playItem(
        queueId: String,
        queueItemId: String,
        seekPositionSeconds: Int?,
    ) {
        command("player_queues/play_index", queueId, queueItemId, seekPositionSeconds)
        jump(queueId, indexOf(queueId, queueItemId), seekPositionSeconds)
    }

    private fun jump(
        queueId: String,
        index: Int,
        seekPositionSeconds: Int?,
    ) {
        val queue = queueOf(queueId)
        if (index !in queue.items.indices) throw notFound("player_queues/play_index", index.toString())
        queue.currentIndex = index
        queue.elapsed = seekPositionSeconds?.toDouble() ?: 0.0
        queue.state = MaPlaybackState.Playing
        queueChanged(queueId)
    }

    override suspend fun setShuffle(
        queueId: String,
        enabled: Boolean,
    ) {
        command("player_queues/shuffle", queueId, enabled)
        queueOf(queueId).shuffle = enabled
        queueChanged(queueId)
    }

    override suspend fun setRepeat(
        queueId: String,
        mode: MaRepeatMode,
    ) {
        command("player_queues/repeat", queueId, mode.wire)
        queueOf(queueId).repeat = mode
        queueChanged(queueId)
    }

    override suspend fun deleteItem(
        queueId: String,
        queueItemId: String,
    ) {
        command("player_queues/delete_item", queueId, queueItemId)
        val queue = queueOf(queueId)
        val index = indexOf(queueId, queueItemId)
        queue.items.removeAt(index)
        val current = queue.currentIndex
        if (current != null && index < current) queue.currentIndex = current - 1
        if (queue.items.isEmpty()) queue.currentIndex = null
        queueChanged(queueId, itemsChanged = true)
    }

    override suspend fun moveItem(
        queueId: String,
        queueItemId: String,
        posShift: Int,
    ) {
        command("player_queues/move_item", queueId, queueItemId, posShift)
        val queue = queueOf(queueId)
        val from = indexOf(queueId, queueItemId)
        val playing = queue.currentIndex?.let { queue.items[it] }
        val item = queue.items.removeAt(from)
        queue.items.add((from + posShift).coerceIn(0, queue.items.size), item)
        queue.currentIndex = playing?.let { queue.items.indexOf(it) }
        queueChanged(queueId, itemsChanged = true)
    }

    override suspend fun clear(queueId: String) {
        command("player_queues/clear", queueId)
        queueOf(queueId).empty()
        queueChanged(queueId, itemsChanged = true)
    }

    override suspend fun queue(queueId: String): MaPlayerQueue {
        command("player_queues/get", queueId)
        return snapshot(queueId)
    }

    override suspend fun queueItems(
        queueId: String,
        limit: Int,
        offset: Int,
    ): List<MaQueueItem> {
        command("player_queues/items", queueId, limit, offset)
        return queueOf(queueId)
            .items
            .withIndex()
            .drop(offset)
            .take(limit)
            .map { (index, item) -> item.copy(index = index) }
    }

    override suspend fun activeQueue(playerId: String): MaPlayerQueue {
        command("player_queues/get_active_queue", playerId)
        return snapshot(requirePlayer(playerId).queueId)
    }

    override suspend fun setMembers(
        targetPlayer: String,
        add: List<String>,
        remove: List<String>,
    ) {
        command("players/cmd/set_members", targetPlayer, add.joinToString(","), remove.joinToString(","))
        regroup(targetPlayer, add, remove)
    }

    override suspend fun groupMany(
        targetPlayer: String,
        childPlayerIds: List<String>,
    ) {
        command("players/cmd/group_many", targetPlayer, childPlayerIds.joinToString(","))
        regroup(targetPlayer, childPlayerIds, emptyList())
    }

    override suspend fun ungroup(playerId: String) {
        command("players/cmd/ungroup", playerId)
        leaveGroup(playerId)
    }

    override suspend fun ungroupMany(playerIds: List<String>) {
        command("players/cmd/ungroup_many", playerIds.joinToString(","))
        playerIds.forEach(::leaveGroup)
    }

    override suspend fun setVolume(
        playerId: String,
        level: Int,
    ) {
        command("players/cmd/volume_set", playerId, level)
        require(level in 0..100) { "Volume $level is outside 0..100" }
        volumeSnapshots.remove(leaderOf(playerId))
        updatePlayer(playerId) { it.copy(volumeLevel = level) }
        refreshGroupVolume(leaderOf(playerId))
    }

    override suspend fun setMuted(
        playerId: String,
        muted: Boolean,
    ) {
        command("players/cmd/volume_mute", playerId, muted)
        updatePlayer(playerId) { it.copy(volumeMuted = muted) }
    }

    override suspend fun setGroupVolume(
        leaderId: String,
        level: Int,
    ) {
        command("players/cmd/group_volume", leaderId, level)
        applyGroupVolume(leaderId, level)
    }

    override suspend fun groupVolumeUp(leaderId: String) {
        command("players/cmd/group_volume_up", leaderId)
        applyGroupVolume(leaderId, ((requirePlayer(leaderId).groupVolume ?: 0) + GROUP_VOLUME_STEP).coerceAtMost(100))
    }

    override suspend fun groupVolumeDown(leaderId: String) {
        command("players/cmd/group_volume_down", leaderId)
        applyGroupVolume(leaderId, ((requirePlayer(leaderId).groupVolume ?: 0) - GROUP_VOLUME_STEP).coerceAtLeast(0))
    }

    override suspend fun transfer(
        sourceQueueId: String,
        targetQueueId: String,
        autoPlay: Boolean,
    ) {
        command("player_queues/transfer", sourceQueueId, targetQueueId, autoPlay)
        val source = queueOf(sourceQueueId)
        val target = queueOf(targetQueueId)
        target.items.clear()
        target.items += source.items
        target.currentIndex = source.currentIndex
        target.elapsed = source.elapsed
        target.shuffle = source.shuffle
        target.repeat = source.repeat
        target.state = if (autoPlay && target.items.isNotEmpty()) MaPlaybackState.Playing else MaPlaybackState.Paused
        source.empty()
        queueChanged(sourceQueueId, itemsChanged = true)
        queueChanged(targetQueueId, itemsChanged = true)
    }

    // Grouping: the leader's group_members change at once, each member's synced_to only when settled.

    private fun regroup(
        leaderId: String,
        add: List<String>,
        remove: List<String>,
    ) {
        val leader = requirePlayer(leaderId)
        (add + remove).forEach(::requirePlayer)
        val members = (leader.groupMembers.ifEmpty { listOf(leaderId) } + add).distinct() - remove.toSet()
        volumeSnapshots.remove(leaderId)
        updatePlayer(leaderId) { it.copy(groupMembers = members.takeIf { list -> list.size > 1 }.orEmpty()) }
        add.forEach { pendingSync[it] = leaderId }
        remove.forEach { pendingSync[it] = null }
        refreshGroupVolume(leaderId)
        if (settleGroupsImmediately) settleGroupChanges()
    }

    private fun leaveGroup(playerId: String) {
        val player = requirePlayer(playerId)
        val leaderId = leaderOf(playerId)
        if (leaderId == playerId && player.groupMembers.size > 1) {
            // The first remaining member takes over the leader's queue; the old leader's queue is emptied.
            val remaining = player.groupMembers - playerId
            val heir = remaining.first()
            val old = queueOf(playerId)
            val next = queueOf(heir)
            next.items.clear()
            next.items += old.items
            next.currentIndex = old.currentIndex
            next.elapsed = old.elapsed
            next.state = old.state
            old.empty()
            volumeSnapshots.remove(playerId)
            updatePlayer(playerId) { it.copy(groupMembers = emptyList()) }
            updatePlayer(heir) { it.copy(groupMembers = remaining.takeIf { list -> list.size > 1 }.orEmpty()) }
            pendingSync[heir] = null
            (remaining - heir).forEach { pendingSync[it] = heir }
            queueChanged(playerId, itemsChanged = true)
            queueChanged(heir, itemsChanged = true)
        } else if (leaderId != playerId) {
            val members = requirePlayer(leaderId).groupMembers - playerId
            volumeSnapshots.remove(leaderId)
            updatePlayer(leaderId) { it.copy(groupMembers = members.takeIf { list -> list.size > 1 }.orEmpty()) }
            pendingSync[playerId] = null
            refreshGroupVolume(leaderId)
        }
        if (settleGroupsImmediately) settleGroupChanges()
    }

    /** The leader of the group [playerId] is in, by the leaders' lists (which don't lag); itself when standalone. */
    private fun leaderOf(playerId: String): String = players.values.firstOrNull { playerId in it.groupMembers }?.playerId ?: playerId

    // Volume: group volume is the loudest member's, scaled from a snapshot taken at the first group change.

    private fun applyGroupVolume(
        leaderId: String,
        level: Int,
    ) {
        require(level in 0..100) { "Volume $level is outside 0..100" }
        val members = requirePlayer(leaderId).groupMembers.ifEmpty { listOf(leaderId) }
        val base = volumeSnapshots.getOrPut(leaderId) { members.associateWith { requirePlayer(it).volumeLevel ?: 0 } }
        val loudest = base.values.maxOrNull() ?: 0
        base.forEach { (member, from) ->
            val to =
                if (level <= loudest && loudest > 0) {
                    from * level.toDouble() / loudest
                } else {
                    from + (100 - from) * (level - loudest).toDouble() / (100 - loudest).coerceAtLeast(1)
                }
            updatePlayer(member) { it.copy(volumeLevel = to.roundToInt().coerceIn(0, 100)) }
        }
        refreshGroupVolume(leaderId)
    }

    private fun refreshGroupVolume(leaderId: String) {
        val members = requirePlayer(leaderId).groupMembers.ifEmpty { listOf(leaderId) }
        val loudest = members.mapNotNull { requirePlayer(it).volumeLevel }.maxOrNull()
        updatePlayer(leaderId) { it.copy(groupVolume = loudest) }
    }

    // Queues

    private fun queueOf(queueId: String): FakeQueue {
        requirePlayer(queueId)
        return queues.getOrPut(queueId) { FakeQueue() }
    }

    private fun snapshot(queueId: String): MaPlayerQueue {
        val queue = queueOf(queueId)
        val current = queue.currentIndex
        return MaPlayerQueue(
            queueId = queueId,
            displayName = requirePlayer(queueId).displayName,
            active = queue.items.isNotEmpty(),
            state = queue.state,
            items = queue.items.size,
            currentIndex = current,
            indexInBuffer = current,
            elapsedTime = queue.elapsed,
            elapsedTimeLastUpdated = serverNowSeconds,
            shuffleEnabled = queue.shuffle,
            repeatMode = queue.repeat,
            currentItem = current?.let { queue.items.getOrNull(it)?.copy(index = it) },
            nextItem = current?.let { queue.items.getOrNull(it + 1)?.copy(index = it + 1) },
        )
    }

    private fun queueChanged(
        queueId: String,
        itemsChanged: Boolean = false,
    ) {
        val queue = snapshot(queueId)
        eventFlow.tryEmit(MaEvent.QueueUpdated(queue))
        if (itemsChanged) eventFlow.tryEmit(MaEvent.QueueItemsUpdated(queueId))
        val item = queue.currentItem
        updatePlayer(queueId) {
            it.copy(
                playbackState = queue.state,
                currentMedia =
                    item?.let { current ->
                        MaCurrentMedia(current.mediaItem?.uri, current.name, null, null, current.durationSeconds, current.queueItemId, null)
                    },
            )
        }
    }

    private fun indexOf(
        queueId: String,
        queueItemId: String,
    ): Int =
        queueOf(queueId).items.indexOfFirst { it.queueItemId == queueItemId }.takeIf { it >= 0 }
            ?: throw notFound("player_queues", queueItemId)

    private fun queueItem(navidromeId: String) =
        MaQueueItem(
            queueItemId = "fake-item-${nextQueueItemId++}",
            name = navidromeId,
            durationSeconds = TRACK_SECONDS,
            streamDetails = MaStreamDetails(PROVIDER_INSTANCE, navidromeId),
            mediaItem = track(navidromeId),
            image = MaImage("thumb", "mf-$navidromeId", PROVIDER_INSTANCE),
        )

    private fun track(navidromeId: String) =
        MaMediaItem(
            uri = libraryUri(navidromeId),
            itemId = navidromeId,
            provider = "library",
            name = navidromeId,
            mediaType = "track",
            providerMappings = listOf(MaProviderMapping("opensubsonic", PROVIDER_INSTANCE, navidromeId, true)),
            durationSeconds = TRACK_SECONDS,
        )

    private fun requirePlayer(playerId: String): MaPlayer = players[playerId] ?: throw notFound("players", playerId)

    private fun command(
        name: String,
        vararg args: Any?,
    ) {
        if (state.value !is MaConnectionState.Connected) throw MusicAssistantException.Disconnected()
        commands += (listOf(name) + args.filterNotNull().map { it.toString() }).joinToString(" ")
        failNext.removeFirstOrNull()?.let { throw it }
    }

    private fun notFound(
        command: String,
        what: String,
    ) = MusicAssistantException.Command(command, NOT_FOUND, "$what not found")

    private class FakeQueue {
        val items = mutableListOf<MaQueueItem>()
        var currentIndex: Int? = null
        var state = MaPlaybackState.Idle
        var elapsed = 0.0
        var shuffle = false
        var repeat = MaRepeatMode.Off

        fun empty() {
            items.clear()
            currentIndex = null
            state = MaPlaybackState.Idle
            elapsed = 0.0
        }
    }

    companion object {
        const val TOKEN = "fake-ma-token"
        const val LIVING_ROOM = "AA0000000001"
        const val KITCHEN = "AA0000000002"
        const val BATHROOM = "AA0000000003"
        const val PROVIDER_INSTANCE = "opensubsonic--AbCd1234"

        /** The fake's own codes; the real `auth` error code is recorded at the first live check. */
        const val AUTH_ERROR_CODE = 20
        const val NOTHING_TO_PLAY = 2
        const val NOT_FOUND = 999
        const val PLAYER_ON_INPUT = 998
        const val GROUP_VOLUME_STEP = 5
        private const val TRACK_SECONDS = 200.0

        fun libraryUri(navidromeId: String) = "library://track/$navidromeId"

        private fun trackId(uri: String) = uri.removePrefix("opensubsonic://track/").takeIf { it != uri }

        private fun albumId(uri: String) = uri.removePrefix("opensubsonic://album/").takeIf { it != uri }

        fun speaker(
            playerId: String,
            name: String,
            volume: Int,
            others: List<String> = emptyList(),
        ) = MaPlayer(
            playerId = playerId,
            displayName = name,
            provider = "bluesound",
            playbackState = MaPlaybackState.Idle,
            volumeLevel = volume,
            volumeMuted = false,
            volumeControl = "native",
            muteControl = "native",
            groupVolume = volume,
            canGroupWith = others,
            activeSource = playerId,
            supportedFeatures = setOf("play_media", "seek", "pause", "next_previous", "volume_set", "volume_mute", "set_members"),
        )

        /** Three speakers at the volumes the live test used: living room 0, kitchen and bathroom 5. */
        fun defaultSpeakers(): List<MaPlayer> {
            val ids = listOf(LIVING_ROOM, KITCHEN, BATHROOM)
            return listOf(
                speaker(LIVING_ROOM, "Living room", 0, ids - LIVING_ROOM),
                speaker(KITCHEN, "Kitchen", 5, ids - KITCHEN),
                speaker(BATHROOM, "Bathroom", 5, ids - BATHROOM),
            )
        }
    }
}
