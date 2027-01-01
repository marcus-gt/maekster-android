package com.subtracks.data.musicassistant

import android.os.SystemClock
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.PlayEvent
import com.subtracks.data.prefs.MusicAssistantSettings
import com.subtracks.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

enum class CastConnectionState { Off, Offline, Connecting, Connected, Unreachable, NeedsToken }

internal const val CAST_UI_TRANSITION_MS = 500L

@OptIn(ExperimentalCoroutinesApi::class)
class CastSession(
    private val api: MusicAssistantApi,
    settings: Flow<MusicAssistantSettings>,
    activeSourceId: Flow<Long?>,
    offline: Flow<Boolean>,
    networkAvailable: Flow<Boolean>,
    private val decryptToken: (String) -> String?,
    private val scope: CoroutineScope,
    private val mapper: CastQueueMapper,
    private val wallTimeMs: () -> Long = System::currentTimeMillis,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val access: MusicAssistantConnectionAccess = MusicAssistantConnectionAccess(),
    private val savePlay: suspend (PlayEvent) -> Unit = {},
) {
    private data class Configuration(
        val sourceId: Long,
        val url: String,
        val ciphertext: String?,
    )

    /** Why the connection should look again now rather than wait: the app was opened, or the network re-notified. */
    private enum class Wake { Network, Foreground }

    private data class HistoryOccurrence(
        val item: MaQueueItem,
        val startedAtMs: Long,
        val secondsPlayed: Double = 0.0,
    )

    private data class QueueRoute(
        val sourceId: Long,
        val queueId: String,
        val revision: Long = 0,
    )

    private class QueueReplacement(
        val queueId: String,
        val previousItemId: String,
    )

    private val queueCommands = Mutex()
    private val playerUpdates = MutableStateFlow<Map<String, GroupPlayerUpdate>>(emptyMap())
    private var playerUpdateRevision = 0L
    private val foreground = MutableStateFlow(false)

    /** The last network report; null until the first one. */
    private val network = MutableStateFlow<Boolean?>(null)

    /** Counts reports of no network, so a socket opened while the last report was stale drops only on a new one. */
    private val networkLosses = MutableStateFlow(0)

    /** A pending [Wake]; one at a time, the app being opened outranking a network re-notification. */
    private val wake = MutableStateFlow<Wake?>(null)
    private val suspendedUntilForeground = MutableStateFlow(false)
    private val target = MutableStateFlow<String?>(null)
    private val mutableConnection = MutableStateFlow(CastConnectionState.Off)
    val connection = mutableConnection.asStateFlow()
    private val currentPlayers = MutableStateFlow<Map<String, MaPlayer>>(emptyMap())
    internal val playerSnapshot = currentPlayers.asStateFlow()
    internal val groups = GroupCoordinator(playerUpdates)
    private val activeQueue = MutableStateFlow<MaPlayerQueue?>(null)
    val queue = activeQueue.asStateFlow()
    private val replacing = MutableStateFlow<QueueReplacement?>(null)
    internal val playbackQueue =
        combine(queue, replacing) { queue, replacement ->
            queue?.takeUnless { replacement?.queueId == it.queueId && replacement.previousItemId == it.currentItem?.queueItemId }
        }
    private val queueRoute = MutableStateFlow<QueueRoute?>(null)
    private val activeClock = MutableStateFlow<CastClock?>(null)
    val clock = activeClock.asStateFlow()

    val currentItem =
        combine(
            queueRoute.map { it?.sourceId }.distinctUntilChanged(),
            queue.map { it?.currentItem }.distinctUntilChanged(),
        ) { source, item ->
            if (source == null || item == null) null else mapper.map(source, listOf(item)).single()
        }.stateIn(scope, SharingStarted.Eagerly, null)

    val queueItems: Flow<PagingData<CastQueueItem>> =
        queueRoute.transformLatest { route ->
            if (route == null) {
                emit(PagingData.empty())
            } else {
                val size = CastQueuePagingSource.PAGE_SIZE
                var pageSource: CastQueuePagingSource? = null
                try {
                    Pager(PagingConfig(pageSize = size, initialLoadSize = size, maxSize = size * 3, enablePlaceholders = false)) {
                        CastQueuePagingSource(api, mapper, route.sourceId, route.queueId).also { pageSource = it }
                    }.flow.collect { emit(it) }
                } finally {
                    pageSource?.invalidate()
                }
            }
        }

    internal data class SessionNeighbours(
        val currentId: String,
        val previous: CastQueueItem?,
        val next: CastQueueItem?,
    )

    private data class SessionWindow(
        val route: QueueRoute,
        val currentId: String,
        val index: Int?,
        val next: MaQueueItem?,
        val wraps: Boolean,
    )

    internal fun sessionNeighbours(): Flow<SessionNeighbours?> =
        combine(queueRoute, queue) { route, queue ->
            val current = queue?.currentItem
            if (route != null && queue?.queueId == route.queueId && current != null) {
                SessionWindow(route, current.queueItemId, queue.currentIndex, queue.nextItem, queue.repeatMode == MaRepeatMode.All)
            } else {
                null
            }
        }.distinctUntilChanged().transformLatest { window ->
            emit(null)
            if (window == null) return@transformLatest
            val (route, currentId, index, nextItem, wraps) = window
            val next =
                (nextItem ?: if (wraps) sessionNeighbour(route.queueId, 0) else null)
                    ?.takeUnless { it.queueItemId == currentId }
            val previous =
                index
                    ?.takeIf { it > 0 }
                    ?.let { sessionNeighbour(route.queueId, it - 1) }
                    ?.takeUnless { it.queueItemId == currentId || it.queueItemId == next?.queueItemId }
            val mapped = mapper.map(route.sourceId, listOfNotNull(previous, next)).associateBy { it.queueItemId }
            emit(SessionNeighbours(currentId, mapped[previous?.queueItemId], mapped[next?.queueItemId]))
        }

    private suspend fun sessionNeighbour(
        queueId: String,
        index: Int,
    ): MaQueueItem? =
        try {
            api.queueItems(queueId, 1, index).singleOrNull()
        } catch (_: MusicAssistantException) {
            null
        }

    fun positionMs(): Long = positionMs(clock.value)

    internal fun positionMs(snapshot: CastClock?): Long = snapshot?.positionAt(nowMs()) ?: 0

    fun artwork(item: CastQueueItem): CoverArtRef? = mapper.artwork(item)

    val players =
        combine(currentPlayers, connection) { snapshot, state ->
            snapshot.values.toList() to state
        }.transformLatest { (speakers, state) ->
            if (speakers.isNotEmpty()) {
                delay(PLAYER_UPDATE_DELAY_MS)
            } else if (state == CastConnectionState.Connecting || state == CastConnectionState.Connected ||
                state == CastConnectionState.Unreachable
            ) {
                delay(CAST_UI_TRANSITION_MS)
            }
            emit(speakers)
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    internal val preferredGroupLeader = settings.map { it.preferredGroupLeader }.distinctUntilChanged()

    internal val speakerControls = CastSpeakerControls(api, playerSnapshot, connection, scope, nowMs)

    init {
        scope.launch {
            networkAvailable.collect { available ->
                network.value = available
                if (!available) networkLosses.update { it + 1 }
                // Repeated reports (route changes, Android re-notifying) check the socket instead of dropping it.
                if (available) wakeConnection(Wake.Network)
            }
        }
        scope.launch {
            val needed =
                combine(foreground, target, access.testing, suspendedUntilForeground) { visible, speaker, testing, suspended ->
                    !suspended && !testing && (visible || speaker != null)
                }
            val configuration =
                combine(settings, activeSourceId, needed) { saved, sourceId, isNeeded ->
                    if (isNeeded && saved.enabled && sourceId != null && saved.sourceId == sourceId &&
                        saved.url.isNotBlank()
                    ) {
                        Configuration(sourceId, saved.url, saved.tokenCiphertext)
                    } else {
                        null
                    }
                }.distinctUntilChanged()
            var rejectedToken: String? = null
            combine(configuration, offline, ::Pair).distinctUntilChanged().collectLatest { (config, isOffline) ->
                val token = config?.ciphertext?.let(decryptToken)
                when {
                    config == null -> {
                        mutableConnection.value = CastConnectionState.Off
                    }

                    isOffline -> {
                        mutableConnection.value = CastConnectionState.Offline
                    }

                    token.isNullOrBlank() || token == rejectedToken -> {
                        mutableConnection.value = CastConnectionState.NeedsToken
                    }

                    else -> {
                        try {
                            access.use { maintainConnection(config, token) }
                        } catch (_: MusicAssistantException.AuthFailed) {
                            rejectedToken = token
                            mutableConnection.value = CastConnectionState.NeedsToken
                        }
                    }
                }
            }
        }
    }

    fun setForeground(visible: Boolean) {
        // Before the foreground change, so a connection it starts sees the wake and tries even on a stale network report.
        if (visible) wakeConnection(Wake.Foreground)
        foreground.value = visible
        if (visible) suspendedUntilForeground.value = false
    }

    private fun wakeConnection(reason: Wake) {
        wake.update { pending -> if (pending == Wake.Foreground) pending else reason }
    }

    private suspend fun awaitWake(): Wake {
        while (true) {
            wake.first { it != null }
            wake.getAndUpdate { null }?.let { return it }
        }
    }

    internal fun suspendUntilForeground() {
        suspendedUntilForeground.value = true
    }

    fun setSpeakerTarget(playerId: String?) {
        target.value = playerId
    }

    internal suspend fun commandQueue(
        playerId: String,
        replacingQueue: Boolean = false,
        command: suspend MusicAssistantApi.(String, MaPlayerQueue?) -> Unit,
    ) = queueCommands.withLock {
        if (target.value != playerId) return@withLock
        val player = currentPlayers.value[playerId]
        if (connection.value != CastConnectionState.Connected || player?.available != true) {
            throw MusicAssistantException.Disconnected()
        }
        val queueId = player.queueId
        val snapshot = activeQueue.value?.takeIf { it.queueId == queueId }
        val previous = if (replacingQueue) (snapshot ?: api.queue(queueId)).currentItem else null
        val replacement = previous?.let { QueueReplacement(queueId, it.queueItemId) }
        if (replacement != null) replacing.value = replacement
        try {
            api.command(queueId, snapshot)
        } catch (failure: Throwable) {
            if (replacement != null) replacing.compareAndSet(replacement, null)
            throw failure
        }
        if (replacement != null) {
            scope.launch {
                delay(3_000)
                replacing.compareAndSet(replacement, null)
            }
        }
    }

    internal suspend fun quietSpeakerQueue(playerId: String) =
        commandQueue(playerId) { queueId, _ ->
            if (!requireSpeaker(queueId).onOtherSource) pauseIfPlaying(queueId)
        }

    internal suspend fun moveQueue(
        fromPlayerId: String,
        toPlayerId: String,
        moveMembers: Boolean,
        preferredLeader: String?,
        onMoved: suspend () -> Unit,
    ) = groups.run(toPlayerId) {
        commandQueue(fromPlayerId) { sourceId, snapshot ->
            val source = requireSpeaker(sourceId)
            val destination = requireSpeaker(toPlayerId)
            if (sourceId == toPlayerId) {
                onMoved()
                return@commandQueue
            }
            if (source.onOtherSource || (snapshot ?: queue(sourceId)).items == 0) {
                val destinationLeader = requireSpeaker(destination.queueId)
                if (!destinationLeader.onOtherSource) pauseIfPlaying(destinationLeader.playerId)
                onMoved()
                return@commandQueue
            }

            val members = source.groupMembers - sourceId - toPlayerId
            if (moveMembers && !destination.canTakeGroupMembers(members, preferredLeader)) {
                throw MusicAssistantException.Protocol("Cannot move the source members to this speaker")
            }

            detachFollower(destination)
            transfer(sourceId, toPlayerId, autoPlay = true)
            onMoved()

            if (members.isNotEmpty()) {
                changeMembers(sourceId, remove = members)
                if (moveMembers) {
                    changeMembers(toPlayerId, add = members)
                }
            }
        }
    }

    internal suspend fun setGrouped(
        targetId: String,
        speakerId: String,
        grouped: Boolean,
        onTargetChanged: suspend (String) -> Unit,
    ) = groups.run(speakerId) {
        val preferred = preferredGroupLeader.first()
        commandQueue(targetId) { leaderId, snapshot ->
            val leader = requireSpeaker(leaderId)
            val speaker = requireSpeaker(speakerId)
            val members = leader.groupMembers - leaderId
            if (grouped) {
                if (speakerId == leaderId || speaker.syncedTo == leaderId) return@commandQueue
                if (!speaker.canJoin(leader, preferred)) return@commandQueue
                val before = snapshot ?: queue(leaderId)
                val position = if (snapshot == null) before.elapsedTime.toPositionMs() else positionMs()
                if (speakerId == preferred) {
                    regroupUnderPreferred(leaderId, speaker, members, before, onTargetChanged)
                    restorePositionAfterJoin(speakerId, before, position)
                } else {
                    detachFollower(speaker)
                    changeMembers(leaderId, add = listOf(speakerId))
                    restorePositionAfterJoin(leaderId, before, position)
                }
            } else if (speakerId == leaderId && members.isNotEmpty()) {
                val revision = playerUpdateRevision
                ungroup(leaderId)
                onTargetChanged(groups.awaitLeaderRemoval(leaderId, members, revision))
                pauseDetachedSpeaker(leaderId)
            } else if (speaker.syncedTo == leaderId) {
                changeMembers(leaderId, remove = listOf(speakerId))
                if (targetId == speakerId) onTargetChanged(leaderId)
                pauseDetachedSpeaker(speakerId)
            }
        }
    }

    internal suspend fun recoverGroup(speakerId: String) =
        groups.run(speakerId, recover = true) {
            queueCommands.withLock {
                if (connection.value != CastConnectionState.Connected) throw MusicAssistantException.Disconnected()
                val snapshot = currentPlayers.value
                val speaker = requireSpeaker(speakerId)
                val detached =
                    speaker.syncedTo == null && speaker.groupMembers.isEmpty() &&
                        snapshot.values.none { speakerId in it.groupMembers }
                val revision = playerUpdateRevision
                api.ungroup(speakerId)
                if (!detached) groups.awaitMembers(listOf(speakerId), leader = null, afterRevision = revision)
            }
        }

    private suspend fun MusicAssistantApi.regroupUnderPreferred(
        leaderId: String,
        preferred: MaPlayer,
        members: List<String>,
        queue: MaPlayerQueue,
        onTargetChanged: suspend (String) -> Unit,
    ) {
        detachFollower(preferred)
        transfer(leaderId, preferred.playerId, autoPlay = queue.state == MaPlaybackState.Playing)
        onTargetChanged(preferred.playerId)
        if (members.isNotEmpty()) {
            changeMembers(leaderId, remove = members)
        }
        changeMembers(preferred.playerId, add = members + leaderId)
    }

    private suspend fun MusicAssistantApi.restorePositionAfterJoin(
        queueId: String,
        before: MaPlayerQueue,
        positionMs: Long,
    ) {
        val itemId = before.currentItem?.queueItemId ?: return
        if (before.state != MaPlaybackState.Playing || positionMs < 3_000) return
        val after = queue(queueId)
        if (after.state == MaPlaybackState.Playing && after.currentItem?.queueItemId == itemId && after.elapsedTime in 0.0..1.0) {
            seek(queueId, (positionMs / 1_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
    }

    private suspend fun MusicAssistantApi.pauseDetachedSpeaker(playerId: String) {
        val player = currentPlayers.value[playerId] ?: return
        if (player.available && player.syncedTo == null && player.groupMembers.none { it != playerId }) {
            pauseIfPlaying(playerId)
        }
    }

    private suspend fun MusicAssistantApi.pauseIfPlaying(queueId: String) {
        if (queue(queueId).state == MaPlaybackState.Playing) pause(queueId)
    }

    private suspend fun MusicAssistantApi.detachFollower(speaker: MaPlayer) {
        val leader = speaker.syncedTo ?: return
        changeMembers(leader, remove = listOf(speaker.playerId))
    }

    private suspend fun MusicAssistantApi.changeMembers(
        leader: String,
        add: List<String> = emptyList(),
        remove: List<String> = emptyList(),
    ) {
        val revision = playerUpdateRevision
        setMembers(leader, add = add, remove = remove)
        if (add.isNotEmpty()) groups.awaitMembers(add, leader, revision)
        if (remove.isNotEmpty()) groups.awaitMembers(remove, leader = null, afterRevision = revision)
    }

    private fun requireSpeaker(id: String): MaPlayer =
        currentPlayers.value[id]?.takeIf { it.available } ?: throw MusicAssistantException.Disconnected()

    internal data class PhoneQueue(
        val songIds: List<String>,
        val cursor: Int,
        val positionMs: Long,
        val skipped: Int,
    )

    /**
     * Pauses [playerId]'s queue and reads it for the phone. [releaseGroup] also takes the other speakers out of its
     * group ("This phone"); stopping casting leaves the group as it is.
     */
    internal suspend fun handBackQueue(
        playerId: String,
        sourceId: Long,
        releaseGroup: Boolean = true,
        onReady: suspend (PhoneQueue) -> Unit,
    ) = groups.run(playerId) {
        commandQueue(playerId) { queueId, _ ->
            val leader = requireSpeaker(queueId)
            // On an input (TV) the speakers play the input, not the queue, and MA may refuse a pause: leave the
            // speakers and their group alone and only take the queue.
            if (!leader.onOtherSource) pause(queueId)
            val imported = readQueueForPhone(queueId, sourceId)
            val members = leader.groupMembers - queueId
            if (releaseGroup && members.isNotEmpty() && !leader.onOtherSource) changeMembers(queueId, remove = members)
            onReady(imported)
        }
    }

    internal data class IdleOutput(
        val playerId: String,
        val signature: String,
    )

    private data class IdleObservation(
        val playerId: String,
        val signature: String?,
        val canResumeTimer: Boolean,
    )

    internal fun idleOutputExpirations(
        selectedSpeaker: Flow<String?>,
        load: suspend (String) -> Pair<String, Long>?,
        save: suspend (String, Pair<String, Long>?) -> Unit,
    ): Flow<IdleOutput> =
        combine(selectedSpeaker, connection, playerSnapshot, queue) { selected, state, players, queue ->
            val queueId = players[selected]?.takeIf { it.available }?.queueId
            val leader = players[queueId]
            if (selected == null || state != CastConnectionState.Connected || leader?.available != true ||
                queue == null || queue.queueId != queueId
            ) {
                null
            } else {
                IdleObservation(
                    selected,
                    leader.idleSignature(queue),
                    queue.elapsedTimeLastUpdated?.let { it.isFinite() && it > 0 } == true,
                )
            }
        }.distinctUntilChanged().transformLatest { observation ->
            if (observation == null) return@transformLatest
            val (playerId, signature, canResumeTimer) = observation
            if (signature == null) {
                save(playerId, null)
                return@transformLatest
            }

            val now = wallTimeMs()
            val saved = if (canResumeTimer) load(playerId) else null
            val since = saved?.takeIf { it.first == signature && it.second in 0..now }?.second ?: now
            if (canResumeTimer && saved != (signature to since)) save(playerId, signature to since)
            if (!canResumeTimer) save(playerId, null)
            delay((IDLE_OUTPUT_TIMEOUT_MS - (now - since)).coerceAtLeast(0L))
            while (true) {
                emit(IdleOutput(playerId, signature))
                delay(IDLE_OUTPUT_RETRY_MS)
            }
        }

    internal suspend fun releaseIdleOutput(
        expired: IdleOutput,
        onReleased: suspend () -> Unit,
    ) = groups.run(expired.playerId) {
        commandQueue(expired.playerId) { queueId, _ ->
            val selected = player(expired.playerId)
            if (!selected.available || selected.queueId != queueId) return@commandQueue
            val leader = if (selected.playerId == queueId) selected else player(queueId)
            if (leader.idleSignature(queue(queueId)) != expired.signature) return@commandQueue
            val members = leader.groupMembers - queueId
            if (members.isNotEmpty()) changeMembers(queueId, remove = members)
            onReleased()
        }
    }

    private fun MaPlayer.idleSignature(queue: MaPlayerQueue): String? {
        if (!available || queueId != queue.queueId || onOtherSource || playbackState == MaPlaybackState.Playing ||
            (queue.state != MaPlaybackState.Idle && queue.state != MaPlaybackState.Paused)
        ) {
            return null
        }
        return listOf(queue.state, queue.elapsedTimeLastUpdated, queue.elapsedTime, queue.currentItem?.queueItemId, queue.queueId)
            .joinToString("|")
    }

    private suspend fun MusicAssistantApi.readQueueForPhone(
        queueId: String,
        sourceId: Long,
    ): PhoneQueue {
        val queue = queue(queueId)
        val position = CastClock.fromQueue(queue, wallTimeMs(), nowMs()).positionAt(nowMs())
        val songs = mutableListOf<String>()
        var cursor = 0
        var keepPosition = false
        var offset = 0
        var skipped = 0
        val current = queue.currentIndex ?: 0
        while (offset < queue.items) {
            val limit = minOf(CastQueuePagingSource.PAGE_SIZE, queue.items - offset)
            val items = queueItems(queueId, limit, offset)
            if (items.size != limit) throw MusicAssistantException.Protocol("The speaker queue changed during hand-back")
            val page =
                items.mapIndexed { index, item ->
                    queue.currentItem?.takeIf { offset + index == current && it.queueItemId == item.queueItemId } ?: item
                }
            mapper.mirroredSongIds(sourceId, page).forEachIndexed { index, id ->
                if (id == null) {
                    skipped++
                } else {
                    if (offset + index < current) cursor++
                    if (offset + index == queue.currentIndex) keepPosition = true
                    songs += id
                }
            }
            offset += items.size
        }
        return PhoneQueue(songs, cursor.coerceAtMost(songs.lastIndex).coerceAtLeast(0), if (keepPosition) position else 0, skipped)
    }

    /**
     * Keeps one socket open until cancelled. Retries stay [CastConnectionState.Connecting] for [UNREACHABLE_AFTER_MS];
     * then [CastConnectionState.Unreachable] holds through later retries so the status doesn't flicker. A [Wake] cuts a
     * backoff short, and while connected it checks the socket instead of replacing it.
     */
    private suspend fun maintainConnection(
        configuration: Configuration,
        token: String,
    ): Unit =
        coroutineScope {
            var backoffMs = INITIAL_BACKOFF_MS
            var grace: Job? = null

            fun retrying(fresh: Boolean = false) {
                if (fresh) {
                    grace?.cancel()
                    grace = null
                } else if (mutableConnection.value == CastConnectionState.Unreachable) {
                    return
                }
                mutableConnection.value = CastConnectionState.Connecting
                if (grace?.isActive != true) {
                    grace =
                        launch {
                            delay(UNREACHABLE_AFTER_MS)
                            mutableConnection.value = CastConnectionState.Unreachable
                        }
                }
            }

            retrying(fresh = true)
            // Opening the app tries once even when the network report says no: it can be stale after a background block.
            var tryAnyway = wake.getAndUpdate { null } == Wake.Foreground
            while (true) {
                if (network.value != true && !tryAnyway) {
                    retrying()
                    combine(network, wake) { available, pending -> available == true || pending != null }.first { it }
                    if (wake.getAndUpdate { null } == Wake.Foreground) {
                        retrying(fresh = true)
                        tryAnyway = true
                    }
                    continue
                }
                tryAnyway = false
                var retryNow = false
                try {
                    retryNow =
                        readConnection(configuration, token) {
                            backoffMs = INITIAL_BACKOFF_MS
                            grace?.cancel()
                            grace = null
                        }
                } catch (failure: MusicAssistantException) {
                    if (failure is MusicAssistantException.AuthFailed) throw failure
                } finally {
                    api.disconnect()
                    currentPlayers.value = emptyMap()
                    playerUpdates.value = emptyMap()
                    clearQueue()
                }
                retrying()
                if (retryNow || network.value != true) continue
                when (withTimeoutOrNull(backoffMs) { awaitWake() }) {
                    null -> {
                        backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                    }

                    Wake.Foreground -> {
                        backoffMs = INITIAL_BACKOFF_MS
                        retrying(fresh = true)
                    }

                    Wake.Network -> {
                        backoffMs = INITIAL_BACKOFF_MS
                    }
                }
            }
        }

    /** Whether the socket still answers; an error reply is an answer too. */
    private suspend fun socketAnswers(): Boolean =
        withTimeoutOrNull(SOCKET_CHECK_TIMEOUT_MS) {
            try {
                api.ping()
                true
            } catch (_: MusicAssistantException.Command) {
                true
            } catch (_: MusicAssistantException) {
                false
            }
        } ?: false

    private fun clearQueue() {
        activeQueue.value = null
        activeClock.value = null
        queueRoute.value = null
    }

    private fun updateQueue(queue: MaPlayerQueue) {
        activeQueue.value = queue
        val replacement = replacing.value
        val itemId = queue.currentItem?.queueItemId
        if (replacement?.queueId == queue.queueId && itemId != null && itemId != replacement.previousItemId) {
            replacing.compareAndSet(replacement, null)
        }
        activeClock.value = CastClock.fromQueue(queue, wallTimeMs(), nowMs())
    }

    /** Reads one connection until its socket closes; true when it closed because it stopped answering a check. */
    private suspend fun readConnection(
        configuration: Configuration,
        token: String,
        onReady: () -> Unit,
    ): Boolean =
        coroutineScope {
            // Preserve full player events received while players/all is in flight.
            var pendingPlayers: MutableMap<String, MaPlayer?>? = mutableMapOf()
            var queueId: String? = null
            var queueRevision = 0L
            var pendingSeek: Pair<Double, Long>? = null
            var occurrence: HistoryOccurrence? = null
            val lossesBefore = networkLosses.value

            fun updateTargetQueue(queue: MaPlayerQueue) {
                val previous = occurrence
                val item = queue.currentItem
                if (previous?.item?.queueItemId != item?.queueItemId) {
                    occurrence = item?.let { HistoryOccurrence(it, wallTimeMs()) }
                    if (previous != null && previous.secondsPlayed >= MINIMUM_LISTENED_SECONDS) {
                        scope.launch {
                            try {
                                mapper
                                    .playHistorySnapshot(
                                        configuration.sourceId,
                                        previous.item,
                                        previous.startedAtMs,
                                        previous.secondsPlayed.toPositionMs(),
                                    )?.let { savePlay(it) }
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (failure: Exception) {
                                Log.w("casting", "failed to save listening history", failure)
                            }
                        }
                    }
                } else if (previous != null && item != null) {
                    occurrence = previous.copy(item = item)
                }
                updateQueue(queue)
            }

            fun updatePlayer(
                id: String,
                player: MaPlayer?,
            ) {
                val pending = pendingPlayers
                if (pending != null) {
                    pending[id] = player
                } else {
                    currentPlayers.value = currentPlayers.value.withPlayer(id, player)
                }
            }

            val events =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    api.events.collect { event ->
                        when (event) {
                            is MaEvent.PlayerAdded -> {
                                updatePlayer(event.player.playerId, event.player)
                            }

                            is MaEvent.PlayerUpdated -> {
                                val id = event.player.playerId
                                updatePlayer(id, event.player)
                                playerUpdates.value = playerUpdates.value + (id to GroupPlayerUpdate(++playerUpdateRevision, event.player))
                            }

                            is MaEvent.PlayerRemoved -> {
                                updatePlayer(event.playerId, null)
                                playerUpdates.value = playerUpdates.value - event.playerId
                            }

                            is MaEvent.QueueUpdated -> {
                                if (event.queue.queueId == queueId) {
                                    queueRevision++
                                    pendingSeek = null
                                    updateTargetQueue(event.queue)
                                }
                            }

                            is MaEvent.QueueItemsUpdated -> {
                                queueRoute.value?.takeIf { it.queueId == event.queueId }?.let {
                                    queueRoute.value = it.copy(revision = it.revision + 1)
                                }
                            }

                            is MaEvent.QueueTimeUpdated -> {
                                if (event.queueId == queueId) {
                                    val now = nowMs()
                                    val clock = activeClock.value
                                    if (clock == null) {
                                        pendingSeek = event.elapsedSeconds to now
                                    } else {
                                        activeClock.value = clock.seek(event.elapsedSeconds, now)
                                    }
                                }
                            }

                            is MaEvent.MediaItemPlayed -> {
                                val current = occurrence
                                val seconds = event.secondsPlayed
                                if (current != null && event.uri != null && event.uri == current.item.mediaItem?.uri &&
                                    seconds != null && seconds.isFinite() && seconds >= 0
                                ) {
                                    occurrence = current.copy(secondsPlayed = seconds)
                                }
                            }
                        }
                    }
                }
            api.connect(configuration.url, token)
            val snapshot = api.players().associateBy { it.playerId }.toMutableMap()
            pendingPlayers.orEmpty().forEach { (id, player) ->
                if (player == null) snapshot.remove(id) else snapshot[id] = player
            }
            pendingPlayers = null
            currentPlayers.value = snapshot.toMap()
            onReady()
            mutableConnection.value = CastConnectionState.Connected

            val queues =
                launch {
                    combine(currentPlayers, target) { speakers, playerId -> speakers[playerId]?.queueId }
                        .distinctUntilChanged()
                        .collectLatest { id ->
                            queueId = id
                            occurrence = null
                            pendingSeek = null
                            clearQueue()
                            if (id != null) {
                                queueRoute.value = QueueRoute(configuration.sourceId, id)
                                val revision = queueRevision
                                val queue = api.queue(id)
                                if (revision == queueRevision) {
                                    updateTargetQueue(queue)
                                    pendingSeek?.let { (seconds, sampledAt) ->
                                        activeClock.value = activeClock.value?.seek(seconds, sampledAt)
                                    }
                                    pendingSeek = null
                                }
                            }
                        }
                }
            var stoppedAnswering = false
            val supervision =
                launch {
                    launch {
                        networkLosses.first { it != lossesBefore }
                        api.disconnect()
                    }
                    while (true) {
                        awaitWake()
                        if (!socketAnswers()) {
                            Log.i("casting", "Music Assistant stopped answering; reconnecting")
                            stoppedAnswering = true
                            api.disconnect()
                            break
                        }
                    }
                }
            api.connection.first { it !is MaConnectionState.Connected }
            supervision.cancel()
            queues.cancel()
            events.cancel()
            stoppedAnswering
        }

    private fun Map<String, MaPlayer>.withPlayer(
        id: String,
        player: MaPlayer?,
    ): Map<String, MaPlayer> = if (player == null) this - id else this + (id to player)

    private companion object {
        const val MINIMUM_LISTENED_SECONDS = 30.0
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L

        /** Below `CAST_CONNECT_TIMEOUT_MS`, which waits for the first state other than Off or Connecting. */
        const val UNREACHABLE_AFTER_MS = 5_000L
        const val SOCKET_CHECK_TIMEOUT_MS = 3_000L
        const val PLAYER_UPDATE_DELAY_MS = 100L
        const val IDLE_OUTPUT_TIMEOUT_MS = 60 * 60 * 1_000L
        const val IDLE_OUTPUT_RETRY_MS = 60_000L
    }
}
