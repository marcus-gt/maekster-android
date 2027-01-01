package com.subtracks.playback

import android.content.res.Resources
import com.subtracks.R
import com.subtracks.UiMessage
import com.subtracks.data.db.SongListSpec
import com.subtracks.data.model.ArtistRef
import com.subtracks.data.model.AudioEncoding
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.QueueEntry
import com.subtracks.data.model.QueueKind
import com.subtracks.data.musicassistant.CastConnectionState
import com.subtracks.data.musicassistant.CastSession
import com.subtracks.data.musicassistant.MaPlayerQueue
import com.subtracks.data.musicassistant.MaRepeatMode
import com.subtracks.data.musicassistant.MusicAssistantApi
import com.subtracks.data.musicassistant.MusicAssistantException
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.QueueSnapshot
import com.subtracks.data.repo.QueueWindowItem
import com.subtracks.data.repo.Shuffle
import com.subtracks.data.repo.ShuffleState
import com.subtracks.data.repo.SourceRepository
import com.subtracks.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.random.Random

data class QueueItem(
    val id: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val coverArtId: String?,
    val durationMs: Long? = null,
    val replayGain: ReplayGain = ReplayGain(),
    val albumContext: Boolean = false,
    val artists: List<ArtistRef> = emptyList(),
    val albumId: String? = null,
    val sourceId: Long? = null,
    val libraryId: String? = null,
    val artistId: String? = null,
)

internal data class PlaybackWindow(
    val items: List<QueueItem>,
    val startIndex: Int,
    val startPositionMs: Long,
)

data class QueueContext(
    val kind: QueueKind,
    val sourceId: Long,
    val refId: String,
)

enum class RepeatMode { Off, All, One }

enum class PlaybackOrigin { Downloaded, Streaming, Transcoding }

data class PlaybackState(
    val item: QueueItem? = null,
    val context: QueueContext? = null,
    val position: Long? = null,
    val isBuffering: Boolean = false,
    val isPlaying: Boolean = false,
    val durationMs: Long = 0,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.Off,
    val layout: Long = 0,
    val audioEncoding: AudioEncoding? = null,
    val playbackOrigin: PlaybackOrigin? = null,
    val canClearUpcoming: Boolean = false,
    val waiting: PlaybackWaiting? = null,
    /** The current song was appended by autoplay after the original queue ran out. */
    val generated: Boolean = false,
    val speakerName: String? = null,
)

/** What the queue is playing from; [similar] when autoplay has taken over from a source that ended. */
data class SourceHeading(
    val title: String,
    val similar: Boolean = false,
)

private sealed interface QueueUndo {
    val entries: List<QueueEntry>
    val cursor: Long
    val current: Long?
    val shuffleOrder: ShuffleState?
    val shuffleSeed: Long? get() = shuffleOrder?.seed
    val upNext: List<QueueEntry>
    val upNextAnchor: Long
}

private data class RemovedUndo(
    override val entries: List<QueueEntry>,
    override val cursor: Long,
    override val current: Long,
    val position: Long,
    val item: QueueItem?,
    override val shuffleOrder: ShuffleState?,
    override val upNext: List<QueueEntry>,
    override val upNextAnchor: Long,
) : QueueUndo

private data class MovedUndo(
    override val entries: List<QueueEntry>,
    override val cursor: Long,
    override val current: Long,
    val from: Long,
    val to: Long,
    override val shuffleOrder: ShuffleState?,
    override val upNext: List<QueueEntry>,
    override val upNextAnchor: Long,
) : QueueUndo

private data class ReloadUndo(
    override val entries: List<QueueEntry>,
    override val cursor: Long,
    override val shuffleOrder: ShuffleState?,
    override val upNext: List<QueueEntry>,
    override val upNextAnchor: Long,
) : QueueUndo {
    override val current: Long? = null
}

private data class ClearedQueueUndo(
    override val entries: List<QueueEntry>,
    override val cursor: Long,
    override val current: Long?,
    override val shuffleOrder: ShuffleState?,
    override val upNext: List<QueueEntry>,
    override val upNextAnchor: Long,
    val positionMs: Long,
) : QueueUndo

private data class PendingPlay(
    val entries: List<QueueEntry>,
    val position: Long,
    val disableShuffle: Boolean,
    val origin: QueueEntry?,
    val sourceLabel: String? = null,
)

private data class PendingShuffle(
    val entries: List<QueueEntry>,
    val origin: QueueEntry?,
)

private data class NetworkRetry(
    val sourceId: Long,
    val position: Long,
    val songId: String,
    val positionMs: Long,
)

class PlaybackController(
    private val sourceRepository: SourceRepository,
    private val queueRepository: QueueRepository,
    private val connection: PlayerConnection,
    private val downloads: DownloadRepository,
    private val showMessage: (UiMessage) -> Unit = {},
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    networkAvailable: Flow<Boolean> = flowOf(true),
    /** Whether a network is up right now, so a play request made before [networkAvailable] reports is not misled. */
    networkAvailableNow: () -> Boolean = { true },
    private val autoplayFactory: ((() -> Boolean) -> AutoplayRefill)? = null,
    private val autoplayPreference: Flow<Boolean>? = null,
    /** More songs from the server's Queue Builder picks: (sourceId, songs to skip, count, downloads only). */
    private val builtQueueRefill: (suspend (Long, Set<String>, Int, Boolean) -> List<String>)? = null,
    val castSession: CastSession? = null,
    private val castPreferences: UserPreferences? = null,
) {
    private val castQueuePlayback = CastQueuePlayback(queueRepository)
    private val _state = MutableStateFlow(PlaybackState())
    private val _positionMs = MutableStateFlow(0L)
    private val selectedTarget = MutableStateFlow<PlaybackTarget>(PlaybackTarget.Phone)
    val target = selectedTarget.asStateFlow()
    internal val speakerControls = castSession?.speakerControls
    private val casting get() = target.value is PlaybackTarget.Speaker
    private var restoreSpeakerJob: Job? = null
    private val displayedPosition = MutableStateFlow(0L)

    val state: StateFlow<PlaybackState> =
        castSession?.let { session ->
            combine(
                _state,
                target,
                session.playerSnapshot,
                session.playbackQueue,
                session.currentItem,
            ) { local, selected, players, queue, item ->
                when (selected) {
                    PlaybackTarget.Phone -> {
                        local
                    }

                    is PlaybackTarget.Speaker -> {
                        castPlaybackState(
                            selected,
                            players,
                            queue,
                            item,
                        )
                    }
                }
            }.stateIn(scope, SharingStarted.Eagerly, PlaybackState())
        } ?: _state

    val positionMs: StateFlow<Long> = if (castSession == null) _positionMs else displayedPosition.asStateFlow()

    val castEnabled: StateFlow<Boolean> =
        castPreferences?.let { preferences ->
            combine(preferences.musicAssistant(), sourceRepository.activeSourceId()) { settings, source ->
                settings.enabled && source != null && source == settings.sourceId
            }.stateIn(scope, SharingStarted.Eagerly, false)
        } ?: MutableStateFlow(false)

    fun selectPlaybackTarget(
        target: PlaybackTarget,
        moveGroupMembers: Boolean = false,
    ): Job? {
        if (target is PlaybackTarget.Speaker && (!castEnabled.value || castSession?.groups?.change?.value != null)) return null
        restoreSpeakerJob?.cancel()
        return scope.launch {
            startLock.withLock {
                if (target == PlaybackTarget.Phone && casting) {
                    leaveSpeaker(resumeOnPhone = true)
                } else if (target is PlaybackTarget.Speaker && casting) {
                    moveCastPlayback(target, moveGroupMembers)
                } else {
                    if (target is PlaybackTarget.Speaker && (!castEnabled.value || !activateSpeakerFromPhone(target))) return@withLock
                    applyTarget(target)
                    castPreferences?.setMusicAssistantSpeaker((target as? PlaybackTarget.Speaker)?.playerId)
                }
            }
        }
    }

    internal fun setSpeakerGrouped(
        speakerId: String,
        grouped: Boolean,
    ) {
        val selected = target.value as? PlaybackTarget.Speaker ?: return
        val session = castSession ?: return
        scope.launch {
            try {
                session.setGrouped(selected.playerId, speakerId, grouped) { id ->
                    applyTarget(PlaybackTarget.Speaker(id))
                    castPreferences?.setMusicAssistantSpeaker(id)
                }
            } catch (_: MusicAssistantException) {
                showMessage(UiMessage(R.string.cast_group_failed))
            }
        }
    }

    internal fun recoverSpeakerGroup(speakerId: String) {
        scope.launch {
            try {
                castSession?.recoverGroup(speakerId)
            } catch (_: MusicAssistantException) {
                showMessage(UiMessage(R.string.cast_group_failed))
            }
        }
    }

    private suspend fun moveCastPlayback(
        destination: PlaybackTarget.Speaker,
        moveGroupMembers: Boolean,
    ) {
        val source = target.value as? PlaybackTarget.Speaker ?: return
        if (source == destination || !castEnabled.value) return
        val session = castSession ?: return
        val preferredLeader = session.preferredGroupLeader.first()
        try {
            session.moveQueue(source.playerId, destination.playerId, moveGroupMembers, preferredLeader) {
                applyTarget(destination)
                castPreferences?.setMusicAssistantSpeaker(destination.playerId)
            }
        } catch (_: MusicAssistantException) {
            showMessage(UiMessage(R.string.cast_move_failed))
        }
    }

    private suspend fun activateSpeakerFromPhone(speaker: PlaybackTarget.Speaker): Boolean {
        val session = castSession ?: return false
        session.setSpeakerTarget(speaker.playerId)
        return try {
            val connected =
                withTimeoutOrNull(CAST_CONNECT_TIMEOUT_MS) {
                    session.connection.first { it != CastConnectionState.Off && it != CastConnectionState.Connecting }
                }
            if (connected != CastConnectionState.Connected) throw MusicAssistantException.Disconnected()
            val handle = player?.takeIf { it.playWhenReady && !it.isEnded }
            if (handle == null) {
                session.quietSpeakerQueue(speaker.playerId)
            } else {
                val localQueue = snapshot ?: throw MusicAssistantException.Protocol("The phone queue is not ready")
                val index = currentPosition() ?: throw MusicAssistantException.Protocol("The phone has no current track")
                val position = handle.currentPositionMs.castSeconds()
                session.commandQueue(speaker.playerId, replacingQueue = true) { queueId, _ ->
                    castQueuePlayback.transferFromPhone(this, queueId, localQueue, index, position)
                }
            }
            true
        } catch (_: MusicAssistantException) {
            session.setSpeakerTarget(null)
            showMessage(UiMessage(R.string.cast_play_failed))
            false
        }
    }

    fun stopCasting() {
        scope.launch { startLock.withLock { leaveSpeaker(resumeOnPhone = false) } }
    }

    /**
     * Leaves the speaker and takes its queue onto the phone, at the same track and position. [resumeOnPhone] ("This
     * phone") plays it there and releases the speaker's group; stopping casting leaves it paused and the group as is.
     * When nothing in the speaker's queue is on the phone, the phone keeps its own queue.
     */
    private suspend fun leaveSpeaker(resumeOnPhone: Boolean) {
        val speaker = target.value as? PlaybackTarget.Speaker ?: return
        val session = castSession ?: return
        val sourceId = sourceRepository.activeSourceIdOnce() ?: return
        var imported = false
        try {
            session.handBackQueue(speaker.playerId, sourceId, releaseGroup = resumeOnPhone) { queue ->
                if (sourceRepository.activeSourceIdOnce() != sourceId) throw MusicAssistantException.Disconnected()
                if (queue.songIds.isNotEmpty()) {
                    queueRepository.replaceWithSpeakerQueue(sourceId, queue.songIds, queue.cursor, queue.positionMs)
                    imported = true
                }
                if (queue.skipped > 0) {
                    showMessage(
                        UiMessage(
                            args = listOf(queue.skipped),
                            pluralsId = R.plurals.cast_missing_on_phone,
                            quantity = queue.skipped,
                        ),
                    )
                }
                applyTarget(PlaybackTarget.Phone, restorePhone = !imported)
            }
        } catch (_: MusicAssistantException) {
            showMessage(UiMessage(R.string.cast_transport_failed))
            return
        }
        if (casting) return
        castPreferences?.setMusicAssistantSpeaker(null)
        if (imported) {
            playbackCommandVersion++
            if (player == null) {
                handBackPlaybackIntent = if (resumeOnPhone) playbackCommandVersion else null
                connect()
            } else {
                restoreLocked(autoplay = resumeOnPhone)
            }
        }
    }

    private fun applyTarget(
        target: PlaybackTarget,
        restorePhone: Boolean = true,
    ) {
        val previous = selectedTarget.value
        val speaker = target as? PlaybackTarget.Speaker
        selectedTarget.value = target
        castSession?.setSpeakerTarget(speaker?.playerId)
        if (speaker != null && previous == PlaybackTarget.Phone) {
            savePosition()
            stopPositionTicker()
            windowJob?.cancel()
            autoplayJob?.cancel()
            networkRetry = null
            player?.pause()
        } else if (speaker == null && previous != PlaybackTarget.Phone && restorePhone) {
            if (snapshot == null && player != null) scope.launch { restore() } else refresh()
        }
    }

    private fun observeCastSession(
        session: CastSession,
        preferences: UserPreferences,
    ) {
        scope.launch {
            combine(_positionMs, target) { local, selected -> local to selected }
                .collectLatest { (local, selected) ->
                    if (selected == PlaybackTarget.Phone) {
                        displayedPosition.value = local
                    } else {
                        while (true) {
                            displayedPosition.value = if (state.value.item == null) 0L else session.positionMs()
                            delay(POSITION_TICK_MS)
                        }
                    }
                }
        }
        scope.launch {
            val selectedSpeaker =
                combine(target, preferences.musicAssistantSpeaker()) { selected, saved ->
                    (selected as? PlaybackTarget.Speaker)?.playerId?.takeIf { it == saved }
                }
            session
                .idleOutputExpirations(selectedSpeaker, preferences::musicAssistantIdle, preferences::setMusicAssistantIdle)
                .collect { expired ->
                    startLock.withLock {
                        if (target.value != PlaybackTarget.Speaker(expired.playerId) || !castEnabled.value) return@withLock
                        try {
                            session.releaseIdleOutput(expired) {
                                preferences.setMusicAssistantSpeaker(null)
                                handBackPlaybackIntent = null
                                applyTarget(PlaybackTarget.Phone)
                            }
                        } catch (_: MusicAssistantException) {
                            // Keep the current output and check again when the session can read its queue.
                        }
                    }
                }
        }
        restoreSpeakerJob =
            scope.launch {
                val id = preferences.musicAssistantSpeaker().first() ?: return@launch
                val settings = preferences.musicAssistant().first()
                if (!settings.enabled || settings.sourceId != sourceRepository.activeSourceId().first { it != null }) return@launch
                val hasIdleCheckpoint = preferences.musicAssistantIdle(id) != null
                session.setSpeakerTarget(id)
                val queue =
                    combine(session.connection, session.playerSnapshot, session.queue) { connection, players, queue ->
                        when {
                            connection != CastConnectionState.Connected -> {
                                null
                            }

                            queue != null -> {
                                val grouped = players[queue.queueId]?.groupMembers.orEmpty().any { it != queue.queueId }
                                queue.items > 0 || (grouped && hasIdleCheckpoint)
                            }

                            id !in players -> {
                                false
                            }

                            else -> {
                                null
                            }
                        }
                    }.first { it != null }
                startLock.withLock {
                    if (queue == true && castEnabled.value) {
                        applyTarget(PlaybackTarget.Speaker(id))
                    } else {
                        session.setSpeakerTarget(null)
                        preferences.setMusicAssistantSpeaker(null)
                    }
                }
            }
        scope.launch {
            // Ignore the initial false before the saved settings and active source have loaded.
            combine(preferences.musicAssistant(), sourceRepository.activeSourceId()) { settings, source ->
                settings.enabled && (source == null || settings.sourceId == source)
            }.collect { enabled ->
                if (!enabled) {
                    restoreSpeakerJob?.cancel()
                    startLock.withLock { applyTarget(PlaybackTarget.Phone) }
                }
            }
        }
    }

    private fun dispatchCastCommand(command: suspend MusicAssistantApi.(String, MaPlayerQueue?) -> Unit): Boolean {
        val speaker = target.value as? PlaybackTarget.Speaker ?: return false
        scope.launch {
            try {
                castSession?.commandQueue(speaker.playerId, command = command)
            } catch (_: MusicAssistantException) {
                showMessage(UiMessage(R.string.cast_transport_failed))
            }
        }
        return true
    }

    private suspend fun playOnSpeaker(
        entries: List<QueueEntry>,
        fallback: () -> Unit,
        replacingQueue: Boolean = true,
        command: suspend MusicAssistantApi.(String, MaPlayerQueue?) -> Unit,
    ) {
        val speaker = target.value as? PlaybackTarget.Speaker ?: return
        val session = castSession ?: return
        try {
            val sourceId = sourceRepository.activeSourceIdOnce()
            if (entries.any { it.sourceId != sourceId }) throw MusicAssistantException.Disconnected()
            session.commandQueue(speaker.playerId, replacingQueue, command)
        } catch (_: MusicAssistantException) {
            showMessage(
                UiMessage(
                    R.string.cast_play_failed,
                    actionLabel = R.string.cast_play_on_phone,
                    onAction = {
                        scope.launch {
                            val switched =
                                startLock.withLock {
                                    if (target.value != speaker) return@withLock false
                                    applyTarget(PlaybackTarget.Phone)
                                    castPreferences?.setMusicAssistantSpeaker(null)
                                    true
                                }
                            if (switched) fallback()
                        }
                    },
                ),
            )
        }
    }

    private fun Long.castSeconds(): Int = (this / 1_000).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    fun playCastItem(queueItemId: String) {
        dispatchCastCommand { queueId, _ -> playItem(queueId, queueItemId) }
    }

    fun currentAudioEncoding(): AudioEncoding? = player?.audioEncoding

    private var player: PlayerHandle? = null
    private var connecting = false
    private var attachment = CompletableDeferred<Boolean>()
    private var pendingPlay: PendingPlay? = null
    private var handBackPlaybackIntent: Long? = null
    private var networkRetry: NetworkRetry? = null
    private var playbackIntentVersion = 0L
    private var playbackCommandVersion = 0L
    private var autoplayEnabled = false

    /** The queue was built by the Queue Builder, so it refills from its own picks whatever the autoplay setting. */
    private var builtQueue = false

    private var wrappedRadioSeeds = emptyList<String>()

    /** The queue is a [QueueCollection.finite] one (a Song Path), so nothing may extend it. */
    private var finiteQueue = false

    private val refillActive: Boolean
        get() = !finiteQueue && (autoplayEnabled || (builtQueue && builtQueueRefill != null) || wrappedRadioSeeds.isNotEmpty())
    private var networkConnected = networkAvailableNow()
    private var autoplayJob: Job? = null
    private var autoplayAttempt: Triple<Long, Long, Long>? = null
    private val autoplay by lazy { autoplayFactory?.invoke { autoplayEnabled } }
    private var pendingShuffle: PendingShuffle? = null
    private var positionJob: Job? = null
    private var windowJob: Job? = null
    private var stallJob: Job? = null
    private val waitingIndicator = PlaybackWaitingIndicator(scope) { refresh() }
    private var stalled = false
    private var unplayableRun = 0
    private val startLock = Mutex()

    private var snapshot: QueueSnapshot? = null
    private var queueSourceId: Long? = null
    private var windowStart = 0L
    private var windowEnd = -1L
    private var lastPosition: Long? = null
    private var layoutVersion = 0L
    private var updating = false
    private var lastEdit: QueueUndo? = null
    private var shuffleEnabled = false
    private var repeatMode = RepeatMode.Off
    private var endedHandled = false
    private var lastSavedPositionMs = 0L

    /**
     * Only downloaded songs can play: offline mode is on, or there is no network (airplane mode, no signal), as
     * iOS treats it. Losing the network never changes the offline mode setting itself.
     */
    internal val offline: Boolean get() = sourceRepository.offline.value || !networkConnected

    /** Offline only because the network is gone: the user still wants streaming once it is back. */
    private val offlineByNetwork: Boolean get() = !sourceRepository.offline.value && !networkConnected

    /**
     * The streamed song that was playing when the network went away. It may be buffered, so it keeps its place
     * among the downloaded songs until it ends or fails, instead of being cut off mid-song.
     */
    private var keptStream: Pair<Long, String>? = null
    private var effectiveOffline: Boolean? = null
    private var windowPositions = LongArray(0)
    private var windowFiltered = false

    init {
        if (castSession != null && castPreferences != null) observeCastSession(castSession, castPreferences)
        scope.launch { autoplayPreference?.distinctUntilChanged()?.collect { setAutoplaySimilar(it) } }
        scope.launch {
            combine(sourceRepository.offline, networkAvailable) { manual, available -> manual to available }
                .collect { (manual, available) ->
                    val networkChanged = networkConnected != available
                    networkConnected = available
                    val nowOffline = manual || !available
                    if (nowOffline != effectiveOffline) {
                        effectiveOffline = nowOffline
                        if (refillActive) {
                            playbackIntentVersion++
                            autoplayJob?.cancel()
                            autoplayAttempt = null
                        }
                        // A song waiting for the network keeps waiting; offline mode means it never comes back.
                        if (manual) networkRetry = null
                        reloadForOffline()
                    } else if (manual && networkRetry != null) {
                        // Offline mode turned on while the network was already gone: the waiting song never comes back.
                        networkRetry = null
                        reloadForOffline()
                    } else if (networkChanged && refillActive) {
                        playbackIntentVersion++
                        autoplayJob?.cancel()
                        autoplayAttempt = null
                    }
                    if (available) retryNetworkPlayback()
                    if (refillActive) refresh()
                }
        }
        scope.launch {
            sourceRepository.activeSourceId().collect { sourceId ->
                if (queueSourceId != null && sourceId != queueSourceId) {
                    playbackIntentVersion++
                    stop()
                }
            }
        }
        scope.launch {
            sourceRepository.quality.drop(1).collect {
                try {
                    reloadQuality()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    /** A player is connected and the saved queue restored. Unlike [ready], it turns false when the service stops. */
    private val connected = MutableStateFlow(false)

    internal suspend fun sessionAlbum(
        sourceId: Long,
        albumId: String,
        ordinal: Long,
        publish: (PlaybackWindow) -> Unit,
    ) = sessionPlay(listOf(queueRepository.albumEntry(sourceId, albumId)), ordinal, publish)

    /**
     * The session (Android Auto) twin of [play]: writes the same queue, then hands the window to [publish] for Media3 to
     * apply instead of applying it here.
     */
    internal suspend fun sessionPlay(
        entries: List<QueueEntry>,
        startPosition: Long,
        publish: (PlaybackWindow) -> Unit,
        disableShuffle: Boolean = false,
        sourceLabel: String? = null,
    ) = withSessionPlayer(publish) { deliver ->
        requireActiveSource(entries)
        playbackCommandVersion++
        unplayableRun = 0
        startLocal(entries, startPosition, disableShuffle, sourceLabel = sourceLabel, publish = deliver)
    }

    /** The session twin of [shufflePlay]. */
    internal suspend fun sessionShuffle(
        entries: List<QueueEntry>,
        publish: (PlaybackWindow) -> Unit,
    ) = withSessionPlayer(publish) { deliver ->
        requireActiveSource(entries)
        startShuffledLocal(entries, origin = null, publish = deliver)
    }

    /** The session twin of [playMix]: [sourceLabel] is the stored label the phone's player would pass. */
    internal suspend fun sessionMix(
        sourceId: Long,
        songIds: List<String>,
        sourceLabel: String,
        publish: (PlaybackWindow) -> Unit,
    ) {
        require(songIds.isNotEmpty())
        sessionPlay(songIds.map { queueRepository.songEntry(sourceId, it) }, 0, publish, disableShuffle = true, sourceLabel = sourceLabel)
    }

    private suspend fun requireActiveSource(entries: List<QueueEntry>) {
        val active = sourceRepository.activeSourceIdOnce()
        require(entries.isNotEmpty() && entries.all { it.sourceId == active })
    }

    internal suspend fun sessionResume(publish: (PlaybackWindow) -> Unit) =
        withSessionPlayer(publish) { deliver ->
            check(player?.currentItem == null)
            restoreLocked(autoplay = false, publish = deliver)
        }

    private suspend fun withSessionPlayer(
        publish: (PlaybackWindow) -> Unit,
        plan: suspend ((PlaybackWindow) -> Unit) -> Unit,
    ) = startLock.withLock {
        check(!casting && pendingPlay == null && pendingShuffle == null)
        connect()
        check(withTimeoutOrNull(RESUME_CONNECT_TIMEOUT_MS) { attachment.await() } == true)
        val handle = checkNotNull(player)
        check(!casting)
        var delivered = false
        plan { window ->
            check(handle === player && !casting)
            publish(window)
            delivered = true
        }
        check(player === handle)
        _ready.value = true
        connected.value = true
        check(delivered)
    }

    fun connect() {
        if (player != null || connecting) return
        connecting = true
        attachment = CompletableDeferred()
        connection.connect(
            onConnected = { handle ->
                connecting = false
                player = handle
                handle.addListener(playerListener)
                attachment.complete(true)
                scope.launch {
                    val pending = pendingPlay
                    pendingPlay = null
                    val shuffle = pendingShuffle
                    pendingShuffle = null
                    when {
                        pending != null -> {
                            start(pending.entries, pending.position, pending.disableShuffle, pending.origin, pending.sourceLabel)
                        }

                        shuffle != null -> {
                            startShuffled(shuffle.entries, shuffle.origin)
                        }

                        else -> {
                            restore(onConnect = true)
                        }
                    }
                    if (player === handle) {
                        _ready.value = true
                        connected.value = true
                    }
                }
            },
            onDisconnected = {
                attachment.complete(false)
                player = null
                connected.value = false
                connecting = false
                scope.launch { stop() }
                _ready.value = true
            },
        )
    }

    fun playAlbum(
        sourceId: Long,
        albumId: String,
        startOrdinal: Long,
    ) = playContext(queueRepository.albumEntry(sourceId, albumId), startOrdinal)

    fun playSong(
        sourceId: Long,
        songId: String,
    ) = playContext(queueRepository.songEntry(sourceId, songId), 0)

    /** Plays the playlist from the entry at server [playlistPosition]; entries the queue skips (hidden songs) don't count. */
    fun playPlaylist(
        sourceId: Long,
        playlistId: String,
        playlistPosition: Long,
    ) {
        scope.launch {
            val ordinal = queueRepository.playlistOrdinal(sourceId, playlistId, playlistPosition)
            playContext(queueRepository.playlistEntry(sourceId, playlistId), ordinal)
        }
    }

    fun playGenre(
        sourceId: Long,
        genre: String,
        startOrdinal: Long,
    ) = playContext(queueRepository.genreEntry(sourceId, genre), startOrdinal)

    fun playDownloaded(
        sourceId: Long,
        startOrdinal: Long,
    ) = playContext(queueRepository.downloadedEntry(sourceId), startOrdinal)

    fun playStarred(
        sourceId: Long,
        startOrdinal: Long,
    ) = playContext(queueRepository.starredEntry(sourceId), startOrdinal)

    fun playAlbumInOrder(
        sourceId: Long,
        albumId: String,
    ) = playContext(queueRepository.albumEntry(sourceId, albumId), 0, disableShuffle = true)

    fun playPlaylistInOrder(
        sourceId: Long,
        playlistId: String,
    ) = playContext(queueRepository.playlistEntry(sourceId, playlistId), 0, disableShuffle = true)

    fun shuffleAlbum(
        sourceId: Long,
        albumId: String,
    ) = shuffleContext(queueRepository.albumEntry(sourceId, albumId))

    fun shufflePlaylist(
        sourceId: Long,
        playlistId: String,
    ) = shuffleContext(queueRepository.playlistEntry(sourceId, playlistId))

    fun shuffleArtist(
        sourceId: Long,
        artistId: String,
    ) = shuffleContext(queueRepository.artistEntry(sourceId, artistId))

    fun shuffleGenre(
        sourceId: Long,
        genre: String,
    ) = shuffleContext(queueRepository.genreEntry(sourceId, genre))

    /**
     * Plays one artist-page shelf (Albums, EPs, Singles…) in its listed order, or shuffles it: one album reference
     * per release, so nothing is copied and album gain context is retained.
     */
    fun playAlbums(
        sourceId: Long,
        albumIds: List<String>,
        shuffled: Boolean,
        artistId: String? = null,
    ) {
        if (albumIds.isEmpty()) return
        val entries = albumIds.map { queueRepository.albumEntry(sourceId, it) }
        val origin = artistId?.let { queueRepository.artistEntry(sourceId, it) }
        if (shuffled) shufflePlay(entries, origin) else play(entries, 0, disableShuffle = true, origin = origin)
    }

    /**
     * Plays a short list of songs (the artist page's Top songs) in its order from [startIndex], or shuffles it.
     * One song entry per song, so the list is bounded by its own size; the queue is labelled as the artist.
     */
    fun playSongs(
        sourceId: Long,
        songIds: List<String>,
        startIndex: Int,
        shuffled: Boolean,
        artistId: String? = null,
    ) {
        if (songIds.isEmpty()) return
        val entries = songIds.map { queueRepository.songEntry(sourceId, it) }
        val origin = artistId?.let { queueRepository.artistEntry(sourceId, it) }
        if (shuffled) {
            shufflePlay(entries, origin)
        } else {
            play(entries, startIndex.coerceIn(0, songIds.lastIndex).toLong(), disableShuffle = true, origin = origin)
        }
    }

    /** Plays or shuffles the artist's Appears On: only the songs crediting them on other artists' albums. */
    fun playArtistAppearances(
        sourceId: Long,
        artistId: String,
        shuffled: Boolean,
    ) {
        val entry = queueRepository.artistAppearancesEntry(sourceId, artistId)
        if (shuffled) shuffleContext(entry) else playContext(entry, 0, disableShuffle = true)
    }

    /**
     * Plays a mix (Smart Shuffle) in its given order: one song entry per pick, labelled as [collection] (or the
     * [sourceLabel] it stores, such as an artist radio's). The mix is already shuffled, so shuffle mode is turned
     * off. Bounded by the mix size, never a whole table.
     */
    internal fun playMix(
        sourceId: Long,
        songIds: List<String>,
        collection: QueueCollection,
        sourceLabel: String = collection.storedLabel,
    ) {
        if (songIds.isEmpty()) return
        play(songIds.map { queueRepository.songEntry(sourceId, it) }, 0, disableShuffle = true, sourceLabel = sourceLabel)
    }

    fun shuffleStarred(sourceId: Long) = shuffleContext(queueRepository.starredEntry(sourceId))

    fun shuffleDownloaded(sourceId: Long) = shuffleContext(queueRepository.downloadedEntry(sourceId))

    /** Plays the Library's Songs list as shown (sorted, filtered, searched) from [startOrdinal]. */
    fun playLibrarySongs(
        sourceId: Long,
        spec: SongListSpec,
        startOrdinal: Long,
        disableShuffle: Boolean = false,
    ) = playContext(queueRepository.libraryEntry(sourceId, spec), startOrdinal, disableShuffle)

    fun shuffleLibrarySongs(
        sourceId: Long,
        spec: SongListSpec,
    ) = shuffleContext(queueRepository.libraryEntry(sourceId, spec))

    internal fun playFavoriteSongs(
        sourceId: Long,
        spec: SongListSpec,
        startOrdinal: Long,
        shuffled: Boolean,
        inOrder: Boolean,
    ) {
        val entries = listOf(queueRepository.libraryEntry(sourceId, spec))
        val origin = queueRepository.starredEntry(sourceId)
        if (shuffled) shufflePlay(entries, origin) else play(entries, startOrdinal, disableShuffle = inOrder, origin = origin)
    }

    private fun playContext(
        entry: QueueEntry,
        start: Long,
        disableShuffle: Boolean = false,
    ) = play(listOf(entry), start, disableShuffle)

    private fun shuffleContext(entry: QueueEntry) = shufflePlay(listOf(entry))

    private fun shufflePlay(
        entries: List<QueueEntry>,
        origin: QueueEntry? = null,
    ) {
        if (player == null && !casting) {
            pendingShuffle = PendingShuffle(entries, origin)
            connect()
            return
        }
        scope.launch { startShuffled(entries, origin) }
    }

    private suspend fun startShuffled(
        entries: List<QueueEntry>,
        origin: QueueEntry? = null,
    ) = startLock.withLock {
        if (casting) {
            playOnSpeaker(entries, fallback = { shufflePlay(entries, origin) }) { queueId, _ ->
                castQueuePlayback.start(this, queueId, entries, startPosition = -1, shuffle = true)
            }
            return@withLock
        }
        startShuffledLocal(entries, origin, publish = null)
    }

    private suspend fun startShuffledLocal(
        entries: List<QueueEntry>,
        origin: QueueEntry?,
        publish: ((PlaybackWindow) -> Unit)?,
    ) {
        if (!canStartLibraryEntry(entries.singleOrNull())) return
        val entry = entries.first()
        windowJob?.cancel()
        windowStart = 0
        windowEnd = -1
        lastEdit = null
        endedHandled = false
        val previous = snapshot
        val previousEntry = previous?.entries?.firstOrNull()?.entry
        val same = previousEntry != null && previousEntry.kind == entry.kind && previousEntry.refId == entry.refId
        val avoid = if (same) currentPosition()?.let { previous.flatContext(previous.anchorContextPlay(it)) } else null
        queueRepository.replace(entries, sourceLabel = sourceLabelFor(entries, origin))
        var snap = queueRepository.snapshot()
        if (snap.contextSize == 0L) {
            stopLocked()
            return
        }
        val start = randomIndex(snap.contextSize, avoid)
        queueRepository.setShuffle(pinnedSeed(snap.contextSize, start))
        shuffleEnabled = true
        queueSourceId = entry.sourceId
        queueRepository.setCursor(0)
        snap = queueRepository.snapshot()
        this@PlaybackController.snapshot = snap
        loadWindow(0, autoplay = publish == null, playlistStart = entries.singleOrNull(), publish = publish)
    }

    private fun randomIndex(
        size: Long,
        avoid: Long?,
    ): Long {
        if (size <= 1L) return 0L
        val index = Random.nextLong(size)
        return if (avoid != null && index == avoid) (index + 1L) % size else index
    }

    // A seed whose permutation puts `flat` at play position 0, so the shuffled queue starts on the
    // track that should play instead of somewhere in the middle. Each random seed hits with
    // probability 1/size; fall back to a random seed for queues too large to search.
    private fun pinnedSeed(
        size: Long,
        flat: Long,
    ): Long {
        if (size <= 1L) return Random.nextLong()
        repeat(SEED_PIN_TRIES) {
            val seed = Random.nextLong()
            if (Shuffle.toFlat(seed, size, 0L) == flat) return seed
        }
        return Random.nextLong()
    }

    fun playAt(position: Long) {
        if (casting) return
        playbackCommandVersion++
        scope.launch {
            startLock.withLock {
                val player = player ?: return@withLock
                var snapshot = snapshot ?: return@withLock
                if (snapshot.size == 0L) return@withLock
                val anchor = queueRepository.reanchorFor(snapshot, position)
                if (anchor.changed) {
                    snapshot = readSnapshot()
                    this@PlaybackController.snapshot = snapshot
                    layoutVersion++
                }
                val requested = anchor.position.coerceIn(0, snapshot.size - 1)
                downloads.awaitLoaded()
                val target =
                    if (offline) {
                        downloadedAtOrAfter(snapshot, requested) ?: return@withLock
                    } else {
                        requested
                    }
                windowJob?.cancel()
                queueRepository.setCursor(target)
                if (anchor.changed || !inWindow(target)) {
                    loadWindow(target, autoplay = true)
                } else {
                    player.ensurePrepared()
                    lastPosition = target
                    player.seekToIndex(windowIndexOf(target))
                    player.play()
                    shiftWindowLocked(target)
                    refresh(target)
                }
            }
        }
    }

    suspend fun removeAt(position: Long) =
        startLock.withLock {
            if (casting) return@withLock
            val snapshot = snapshot ?: return@withLock
            if (position !in 0 until snapshot.size) return@withLock
            val player = player ?: return@withLock
            val cursor = queueRepository.cursor()
            val entries = snapshot.entries.map { it.entry }
            val upNext = snapshot.upNext.map { it.entry }
            if (snapshot.size == 1L) {
                queueRepository.removeAt(snapshot, position)
                stopLocked()
                lastEdit = ReloadUndo(entries, cursor, snapshot.shuffle, upNext, snapshot.upNextAnchor)
                return@withLock
            }
            val current = currentPosition() ?: return@withLock
            val playing = player.playWhenReady
            val wasUpNext = snapshot.isUpNext(current)
            val removed = if (position == current) null else queueItemAt(snapshot, position)
            queueRepository.removeAt(snapshot, position)
            var updated = readSnapshot()
            this.snapshot = updated
            windowJob?.cancel()
            if (updated.size == 0L) {
                stopLocked()
                lastEdit = ReloadUndo(entries, cursor, snapshot.shuffle, upNext, snapshot.upNextAnchor)
                return@withLock
            }
            // Derive the current track's new position from the edit. Resolving its song id after
            // the edit can match an identical song elsewhere (a duplicate in the context or the
            // block), so use positions throughout. Removing the playing track resumes at the same
            // slot, which now holds whatever was next (the block, if one is queued).
            var target =
                when {
                    position == current -> {
                        current
                    }

                    wasUpNext -> {
                        val blockIndex = snapshot.upNextIndex(current)
                        val newIndex =
                            if (snapshot.isUpNext(position) && position < current) blockIndex - 1 else blockIndex
                        updated.anchorPlay + 1 + newIndex
                    }

                    else -> {
                        // The current is a context track. Map its flat index through the (possibly
                        // re-derived) order, decremented when a context track before it was removed.
                        val flat = snapshot.flatContext(snapshot.contextPlay(current)) ?: 0L
                        val removedFlat =
                            if (snapshot.isUpNext(position)) null else snapshot.flatContext(snapshot.contextPlay(position))
                        val movedFlat = if (removedFlat != null && removedFlat < flat) flat - 1 else flat
                        updated.combined(if (snapshot.shuffled) updated.playContext(movedFlat) ?: 0L else movedFlat)
                    }
                }.coerceIn(0, updated.size - 1)
            // Keep the up-next block next: after a removal the cursor may have landed on a context
            // track that no longer carries the block (its anchor moved), so re-anchor it there.
            if (updated.upNextSize > 0L && !updated.isUpNext(target)) {
                val reanchored = queueRepository.reanchorFor(updated, target)
                if (reanchored.changed) {
                    updated = readSnapshot()
                    this.snapshot = updated
                    target = reanchored.position
                }
            }
            lastPosition = target
            lastEdit =
                if (removed == null) {
                    ReloadUndo(entries, cursor, snapshot.shuffle, upNext, snapshot.upNextAnchor)
                } else {
                    RemovedUndo(entries, cursor, target, position, removed, snapshot.shuffle, upNext, snapshot.upNextAnchor)
                }
            if (offline) {
                queueRepository.setCursor(target)
                loadWindow(target, autoplay = playing, startPositionMs = 0)
                return@withLock
            }
            if (snapshot.upNextSize > 0L || updated.upNextSize > 0L || snapshot.shuffled) {
                queueRepository.setCursor(target)
                if (position != current) {
                    rebuildWindow(queueRepository.window(updated, target, QUEUE_WINDOW_RADIUS), target)
                    refresh(target)
                } else {
                    loadWindow(target, autoplay = playing, startPositionMs = 0)
                }
                return@withLock
            }
            when {
                position == current -> {
                    loadWindow(target, autoplay = playing, startPositionMs = 0)
                }

                position < windowStart -> {
                    windowStart--
                    windowEnd--
                    shiftWindowLocked(target)
                }

                position <= windowEnd -> {
                    updating = true
                    player.removeAt((position - windowStart).toInt())
                    updating = false
                    windowEnd--
                    shiftWindowLocked(target)
                }

                else -> {
                    shiftWindowLocked(target)
                }
            }
            queueRepository.setCursor(target)
            refresh(target)
        }

    suspend fun move(
        from: Long,
        to: Long,
    ) = startLock.withLock {
        if (casting) return@withLock
        if (from == to) return@withLock
        val snapshot = snapshot ?: return@withLock
        if (from !in 0 until snapshot.size || to !in 0 until snapshot.size) return@withLock
        val player = player ?: return@withLock
        val current = currentPosition() ?: return@withLock
        val cursor = queueRepository.cursor()
        val entries = snapshot.entries.map { it.entry }
        val upNext = snapshot.upNext.map { it.entry }
        val wasUpNext = snapshot.isUpNext(current)
        if (!queueRepository.move(snapshot, from, to)) return@withLock
        val updated = readSnapshot()
        this.snapshot = updated
        // The current track still exists, so derive its new position from the edit instead of
        // resolving its song id, which is ambiguous when the same song appears more than once.
        // A context move can also shift the anchor (and with it an up-next block), so read the
        // position back from the updated snapshot rather than only shifting `current`.
        val target =
            if (wasUpNext) {
                val blockIndex = snapshot.upNextIndex(current)
                val newIndex =
                    if (snapshot.isUpNext(from) && snapshot.isUpNext(to)) {
                        movedCursor(blockIndex, snapshot.upNextIndex(from), snapshot.upNextIndex(to))
                    } else {
                        blockIndex
                    }
                updated.anchorPlay + 1 + newIndex
            } else {
                val play = snapshot.contextPlay(current)
                val newPlay =
                    if (!snapshot.isUpNext(from) && !snapshot.isUpNext(to)) {
                        movedCursor(play, snapshot.contextPlay(from), snapshot.contextPlay(to))
                    } else {
                        play
                    }
                updated.combined(newPlay)
            }.coerceIn(0, updated.size - 1)
        lastPosition = target
        windowJob?.cancel()
        val fromInWindow = from in windowStart..windowEnd
        val toInWindow = to in windowStart..windowEnd
        lastEdit =
            if (fromInWindow == toInWindow) {
                MovedUndo(entries, cursor, target, from, to, snapshot.shuffle, upNext, snapshot.upNextAnchor)
            } else {
                ReloadUndo(entries, cursor, snapshot.shuffle, upNext, snapshot.upNextAnchor)
            }
        if (offline) {
            queueRepository.setCursor(target)
            loadWindow(target, autoplay = player.playWhenReady, startPositionMs = player.currentPositionMs)
            return@withLock
        }
        when {
            fromInWindow && toInWindow && (snapshot.upNextSize == 0L || snapshot.isUpNext(from)) -> {
                updating = true
                player.move((from - windowStart).toInt(), (to - windowStart).toInt())
                updating = false
            }

            !fromInWindow && !toInWindow && (snapshot.upNextSize == 0L || snapshot.isUpNext(from)) -> {
                // The moved track never enters the window, so the playlist is unchanged; only
                // the window's positions shift, and a move that spans it shifts them by one.
                when {
                    from < windowStart && to > windowEnd -> {
                        windowStart--
                        windowEnd--
                    }

                    from > windowEnd && to < windowStart -> {
                        windowStart++
                        windowEnd++
                    }
                }
            }

            else -> {
                rebuildWindow(queueRepository.window(updated, target, QUEUE_WINDOW_RADIUS), target)
            }
        }
        shiftWindowLocked(target)
        queueRepository.setCursor(target)
        refresh(target)
    }

    suspend fun undo() =
        startLock.withLock {
            if (casting) return@withLock
            val undo = lastEdit ?: return@withLock
            val player = player ?: return@withLock
            val playing = player.playWhenReady
            val positionMs = player.currentPositionMs
            queueRepository.replace(
                undo.entries,
                undo.shuffleSeed,
                undo.upNext,
                undo.upNextAnchor,
                queueRepository.sourceLabel(),
                shuffleOrder = undo.shuffleOrder,
            )
            shuffleEnabled = undo.shuffleSeed != null
            val restored = readSnapshot()
            this.snapshot = restored
            lastEdit = null
            if (restored.size == 0L) {
                stopLocked()
                return@withLock
            }
            val target = undo.cursor.coerceIn(0, restored.size - 1)
            lastPosition = target
            val restoredId = queueRepository.itemAt(restored, target)?.song?.id
            windowJob?.cancel()
            if (offline) {
                queueRepository.setCursor(target)
                val restoredPositionMs =
                    (undo as? ClearedQueueUndo)?.let {
                        if (it.current != null && currentPosition() == it.current && player.currentItem?.id == restoredId) {
                            positionMs
                        } else {
                            it.positionMs
                        }
                    } ?: 0
                loadWindow(target, autoplay = playing, startPositionMs = restoredPositionMs)
                return@withLock
            }
            val canMirror =
                undo.current != null &&
                    player.currentItem?.id != null &&
                    player.currentItem?.id == restoredId &&
                    currentPosition() == undo.current
            val mirrored =
                when {
                    !canMirror -> {
                        false
                    }

                    undo is RemovedUndo && undo.item != null -> {
                        if (undo.position < windowStart) {
                            windowStart++
                            windowEnd++
                        } else if (undo.position <= windowEnd) {
                            updating = true
                            player.insertAt((undo.position - windowStart).toInt(), undo.item)
                            updating = false
                            windowEnd++
                        }
                        true
                    }

                    undo is MovedUndo && undo.from in windowStart..windowEnd && undo.to in windowStart..windowEnd -> {
                        updating = true
                        player.move((undo.to - windowStart).toInt(), (undo.from - windowStart).toInt())
                        updating = false
                        true
                    }

                    undo is MovedUndo && undo.from !in windowStart..windowEnd && undo.to !in windowStart..windowEnd -> {
                        when {
                            undo.from < windowStart && undo.to > windowEnd -> {
                                windowStart++
                                windowEnd++
                            }

                            undo.from > windowEnd && undo.to < windowStart -> {
                                windowStart--
                                windowEnd--
                            }
                        }
                        true
                    }

                    else -> {
                        false
                    }
                }
            if (mirrored) {
                shiftWindowLocked(target)
            } else {
                loadWindow(
                    target,
                    autoplay = playing,
                    startPositionMs =
                        if (canMirror) {
                            positionMs
                        } else {
                            (undo as? ClearedQueueUndo)?.positionMs
                                ?: 0
                        },
                )
            }
            queueRepository.setCursor(target)
            refresh(target)
        }

    /**
     * Plays the saved queue from its saved song and position (the Resume shortcut). Connects and restores first
     * when needed, and never replaces or extends the queue. False when there is nothing to resume.
     */
    suspend fun resume(): Boolean {
        if (casting) return false
        connect()
        if (withTimeoutOrNull(RESUME_CONNECT_TIMEOUT_MS) { connected.first { it } } == null) {
            Log.i("playback", "resume: no player connected")
            return false
        }
        val player = player ?: return false
        if (_state.value.item == null) {
            Log.i("playback", "resume: nothing restored")
            return false
        }
        if (networkRetry != null || (player.playWhenReady && !player.isEnded)) return true
        togglePlayPause()
        return true
    }

    fun togglePlayPause() {
        if (dispatchCastCommand { queueId, _ -> playPause(queueId) }) return
        playbackCommandVersion++
        playbackIntentVersion++
        unplayableRun = 0
        val player = player ?: return
        networkRetry?.let { retry ->
            networkRetry = null
            if (queueSourceId == retry.sourceId && currentPosition() == retry.position && player.currentItem?.id == retry.songId) {
                player.pause()
                savePosition()
                refresh()
                return
            }
        }
        if (player.isEnded) {
            player.seekToIndex(player.currentIndex)
            player.play()
            return
        }
        player.ensurePrepared()
        if (player.playWhenReady) {
            player.pause()
            savePosition()
        } else {
            player.play()
        }
    }

    fun next() {
        if (dispatchCastCommand { queueId, _ -> next(queueId) }) return
        playbackCommandVersion++
        unplayableRun = 0
        advance()
    }

    private fun advance() {
        val snapshot = snapshot ?: return
        if (snapshot.size == 0L) return
        val current = currentPosition() ?: return
        if (snapshot.isUpNext(current)) {
            scope.launch { consumeUpNext(current) }
            return
        }
        if (offline) {
            scope.launch {
                downloads.awaitLoaded()
                val target =
                    downloadedAtOrAfter(snapshot, current + 1)
                        ?: if (repeatMode != RepeatMode.Off) downloadedAtOrAfter(snapshot, 0L) else null
                target?.let { jumpTo(it) }
            }
            return
        }
        nextPosition(snapshot, current)?.let { jumpTo(it) }
    }

    private fun nextPosition(
        snapshot: QueueSnapshot,
        current: Long,
    ): Long? =
        when {
            current < snapshot.size - 1 -> current + 1
            repeatMode != RepeatMode.Off -> 0L
            else -> null
        }

    private fun previousPosition(
        snapshot: QueueSnapshot,
        current: Long,
    ): Long? =
        when {
            current > 0 -> current - 1
            repeatMode == RepeatMode.All -> snapshot.size - 1
            else -> null
        }

    private suspend fun consumeUpNext(position: Long) =
        startLock.withLock {
            val snapshot = snapshot ?: return@withLock
            if (!snapshot.isUpNext(position)) return@withLock
            if (position >= snapshot.size - 1 && repeatMode == RepeatMode.Off) return@withLock
            queueRepository.removeUpNextAt(snapshot, snapshot.upNextIndex(position))
            val updated = readSnapshot()
            this.snapshot = updated
            layoutVersion++
            windowJob?.cancel()
            endedHandled = false
            val next = if (position < updated.size) position else 0L
            queueRepository.setCursor(next)
            if (offline) {
                loadWindow(next, autoplay = true)
                return@withLock
            }
            val player = player
            if (next == position && player != null && position - windowStart in 0 until player.itemCount) {
                updating = true
                player.removeAt((position - windowStart).toInt())
                updating = false
                windowEnd--
                shiftWindowLocked(next)
                refresh(next)
            } else {
                loadWindow(next, autoplay = true)
            }
        }

    suspend fun clearUpcoming(): Boolean =
        startLock.withLock {
            if (casting) return@withLock false
            val snapshot = snapshot ?: return@withLock false
            val player = player ?: return@withLock false
            val current = currentPosition() ?: return@withLock false
            if (current >= snapshot.size - 1) return@withLock false
            val savedPositionMs = player.currentPositionMs
            if (!queueRepository.clearUpcoming(snapshot, current)) return@withLock false
            lastEdit =
                ClearedQueueUndo(
                    snapshot.entries.map { it.entry },
                    current,
                    current,
                    snapshot.shuffle,
                    snapshot.upNext.map { it.entry },
                    snapshot.upNextAnchor,
                    savedPositionMs,
                )
            windowJob?.cancel()
            val updated = readSnapshot()
            this.snapshot = updated
            layoutVersion++
            endedHandled = false
            lastPosition = current
            rebuildWindow(queueRepository.window(updated, current, QUEUE_WINDOW_RADIUS), current)
            refresh(current)
            true
        }

    fun clearUpNext() {
        if (casting) return
        scope.launch {
            startLock.withLock {
                val snapshot = snapshot ?: return@withLock
                if (snapshot.upNextSize == 0L) return@withLock
                val player = player ?: return@withLock
                val current = currentPosition() ?: return@withLock
                val wasUpNext = snapshot.isUpNext(current)
                val playing = player.playWhenReady
                val savedPositionMs = player.currentPositionMs
                queueRepository.clearUpNext()
                val updated = readSnapshot()
                this@PlaybackController.snapshot = updated
                layoutVersion++
                windowJob?.cancel()
                endedHandled = false
                val contextPlay = if (wasUpNext) snapshot.anchorPlay + 1 else snapshot.contextPlay(current)
                val target = contextPlay.coerceIn(0, (updated.size - 1).coerceAtLeast(0))
                queueRepository.setCursor(target)
                lastPosition = target
                lastEdit =
                    ClearedQueueUndo(
                        snapshot.entries.map { it.entry },
                        current,
                        if (wasUpNext) null else target,
                        snapshot.shuffle,
                        snapshot.upNext.map { it.entry },
                        snapshot.upNextAnchor,
                        savedPositionMs,
                    )
                if (wasUpNext) {
                    loadWindow(target, autoplay = playing)
                } else {
                    rebuildWindow(queueRepository.window(updated, target, QUEUE_WINDOW_RADIUS), target)
                    refresh(target)
                }
            }
        }
    }

    fun previous() {
        if (dispatchCastCommand { queueId, _ -> previous(queueId) }) return
        playbackCommandVersion++
        unplayableRun = 0
        val player = player ?: return
        if (player.currentPositionMs > RESTART_THRESHOLD_MS) {
            scope.launch {
                startLock.withLock { player.seekTo(0) }
                refresh()
            }
            return
        }
        val snapshot = snapshot ?: return
        if (snapshot.size == 0L) return
        val current = currentPosition() ?: return
        if (offline) {
            scope.launch {
                downloads.awaitLoaded()
                val target =
                    downloadedAtOrBefore(snapshot, current - 1)
                        ?: if (repeatMode == RepeatMode.All) downloadedAtOrBefore(snapshot, snapshot.size - 1) else null
                if (target != null) {
                    jumpTo(target)
                } else {
                    player.seekTo(0)
                    refresh()
                }
            }
            return
        }
        val target = previousPosition(snapshot, current)
        if (target != null) {
            jumpTo(target)
        } else {
            player.seekTo(0)
            refresh()
        }
    }

    fun previousTrack() {
        if (dispatchCastCommand { queueId, _ -> previous(queueId) }) return
        playbackCommandVersion++
        val snapshot = snapshot ?: return
        if (snapshot.size == 0L) return
        val current = currentPosition() ?: return
        if (offline) {
            scope.launch {
                downloads.awaitLoaded()
                val target =
                    downloadedAtOrBefore(snapshot, current - 1)
                        ?: if (repeatMode == RepeatMode.All) downloadedAtOrBefore(snapshot, snapshot.size - 1) else null
                target?.let { jumpTo(it) }
            }
            return
        }
        previousPosition(snapshot, current)?.let { jumpTo(it) }
    }

    fun addToQueue(
        sourceId: Long,
        kind: QueueKind,
        refId: String,
    ) = enqueue(sourceId, kind, refId, playNext = false)

    fun playNext(
        sourceId: Long,
        kind: QueueKind,
        refId: String,
    ) = enqueue(sourceId, kind, refId, playNext = true)

    private fun enqueue(
        sourceId: Long,
        kind: QueueKind,
        refId: String,
        playNext: Boolean,
    ) {
        val entry = QueueEntry(position = 0, sourceId = sourceId, kind = kind, refId = refId)
        scope.launch { enqueue(entry, playNext) }
    }

    private suspend fun enqueue(
        entry: QueueEntry,
        playNext: Boolean,
    ) = startLock.withLock {
        if (casting) {
            playOnSpeaker(listOf(entry), fallback = { playContext(entry, 0) }, replacingQueue = false) { queueId, _ ->
                castQueuePlayback.enqueue(this, queueId, entry, playNext)
            }
            return@withLock
        }
        val snapshot = snapshot ?: return@withLock
        val player = player ?: return@withLock
        if (snapshot.size == 0L) return@withLock
        val current = currentPosition() ?: return@withLock
        val position = queueRepository.addUpNext(snapshot, current, entry, playNext)
        val updated = readSnapshot()
        this.snapshot = updated
        layoutVersion++
        queueRepository.setCursor(position)
        windowJob?.cancel()
        rebuildWindow(queueRepository.window(updated, position, QUEUE_WINDOW_RADIUS), position)
        refresh(position)
    }

    fun setAutoplaySimilar(enabled: Boolean) {
        if (autoplayEnabled == enabled && enabled) return
        playbackIntentVersion++
        autoplayEnabled = enabled
        autoplayJob?.cancel()
        autoplayAttempt = null
        scope.launch {
            startLock.withLock {
                if (!refillActive) truncateAutoplayLocked()
                refresh()
            }
        }
    }

    private suspend fun truncateAutoplayLocked() {
        if (queueRepository.extensionStart() == null) return
        val current = currentPosition() ?: return
        val snap = snapshot ?: return
        queueRepository.setCursor(current)
        if (!queueRepository.truncateExtension(snap)) return
        val updated = readSnapshot()
        snapshot = updated
        layoutVersion++
        windowJob?.cancel()
        rebuildWindow(queueRepository.window(updated, current, QUEUE_WINDOW_RADIUS), current)
    }

    private fun scheduleAutoplay(position: Long?) {
        val snap = snapshot ?: return
        if (!refillActive || shuffleEnabled || repeatMode != RepeatMode.Off ||
            player?.playWhenReady != true || position == null ||
            snap.size - position - 1 > AutoplayRefill.REMAINING_THRESHOLD
        ) {
            autoplayJob?.cancel()
            return
        }
        val coordinator = autoplay ?: return
        val ownPicks: OwnPicks? =
            builtQueueRefill?.takeIf { builtQueue }?.let { refill ->
                { sourceId, excluded, downloadedOnly -> refill(sourceId, excluded, AutoplayRefill.BATCH_SIZE, downloadedOnly) }
            }
        val periodSeeds = wrappedRadioSeeds
        val key = Triple(snap.version, position, playbackIntentVersion)
        if (autoplayAttempt == key) return
        autoplayJob?.cancel()
        autoplayAttempt = key
        autoplayJob =
            scope.launch {
                try {
                    coordinator.extend(snap, position, offline || !networkConnected, ownPicks, periodSeeds) { expected, sourceId, picks ->
                        startLock.withLock {
                            if (!refillActive || autoplayAttempt != key || playbackIntentVersion != key.third ||
                                currentPosition() != position || sourceRepository.activeSourceIdOnce() != sourceId ||
                                shuffleEnabled || repeatMode != RepeatMode.Off
                            ) {
                                return@withLock false
                            }
                            if (!queueRepository.appendExtension(expected, sourceId, picks)) return@withLock false
                            val updated = readSnapshot()
                            snapshot = updated
                            layoutVersion++
                            windowJob?.cancel()
                            rebuildWindow(queueRepository.window(updated, position, QUEUE_WINDOW_RADIUS), position)
                            refresh(position)
                            true
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Log.w("playback", "autoplay refill failed")
                }
            }
    }

    fun cycleRepeat() {
        if (dispatchCastCommand { queueId, queue ->
                val next =
                    when (queue?.repeatMode ?: throw MusicAssistantException.Disconnected()) {
                        MaRepeatMode.Off, MaRepeatMode.Unknown -> MaRepeatMode.All
                        MaRepeatMode.All -> MaRepeatMode.One
                        MaRepeatMode.One -> MaRepeatMode.Off
                    }
                setRepeat(queueId, next)
            }
        ) {
            return
        }
        playbackIntentVersion++
        autoplayAttempt = null
        val next =
            when (repeatMode) {
                RepeatMode.Off -> RepeatMode.All
                RepeatMode.All -> RepeatMode.One
                RepeatMode.One -> RepeatMode.Off
            }
        repeatMode = next
        player?.setRepeatOne(next == RepeatMode.One)
        autoplayJob?.cancel()
        scope.launch {
            startLock.withLock {
                if (next != RepeatMode.Off) truncateAutoplayLocked()
                queueRepository.setRepeat(next.ordinal)
                refresh()
            }
        }
        refresh()
    }

    fun toggleShuffle() {
        if (dispatchCastCommand { queueId, queue ->
                setShuffle(queueId, !(queue ?: throw MusicAssistantException.Disconnected()).shuffleEnabled)
            }
        ) {
            return
        }
        playbackIntentVersion++
        autoplayAttempt = null
        autoplayJob?.cancel()
        scope.launch {
            startLock.withLock {
                if (!shuffleEnabled) truncateAutoplayLocked()
                val snapshot = readSnapshot()
                this@PlaybackController.snapshot = snapshot
                if (snapshot.size == 0L) return@withLock
                player ?: return@withLock
                val current = currentPosition() ?: return@withLock
                val wasUpNext = snapshot.isUpNext(current)
                val blockIndex = snapshot.upNextIndex(current)
                val flat = snapshot.flatContext(snapshot.anchorContextPlay(current)) ?: return@withLock
                windowJob?.cancel()
                val enabling = !shuffleEnabled
                if (enabling) {
                    queueRepository.setShuffle(pinnedSeed(snapshot.contextSize, flat))
                } else {
                    queueRepository.setShuffle(null)
                }
                shuffleEnabled = enabling
                val reordered = readSnapshot()
                this@PlaybackController.snapshot = reordered
                val position =
                    when {
                        wasUpNext -> reordered.anchorPlay + 1 + blockIndex
                        enabling -> reordered.combined(0L)
                        else -> reordered.combined(flat)
                    }
                val anchor = queueRepository.reanchorFor(reordered, position)
                val finalSnapshot = if (anchor.changed) readSnapshot() else reordered
                if (anchor.changed) layoutVersion++
                this@PlaybackController.snapshot = finalSnapshot
                queueRepository.setCursor(anchor.position)
                rebuildWindow(queueRepository.window(finalSnapshot, anchor.position, QUEUE_WINDOW_RADIUS), anchor.position)
                endedHandled = false
                refresh(anchor.position)
            }
        }
    }

    fun seekTo(positionMs: Long) {
        if (dispatchCastCommand { queueId, _ -> seek(queueId, positionMs.castSeconds()) }) return
        autoplayJob?.cancel()
        playbackIntentVersion++
        networkRetry = null
        player?.seekTo(positionMs)
        lastSavedPositionMs = positionMs
        val songId = player?.currentItem?.id
        scope.launch { queueRepository.setPosition(positionMs, songId) }
    }

    fun coverArt(
        item: QueueItem?,
        thumbnail: Boolean = false,
    ): CoverArtRef? =
        if (casting) {
            item?.sourceId?.let { sourceRepository.coverArtForSource(it, item.coverArtId, thumbnail) }
        } else {
            sourceRepository.coverArt(item?.coverArtId, thumbnail)
        }

    suspend fun upcomingItem(): QueueItem? {
        if (casting) return null
        var current: QueueSnapshot? = null
        var position: Long? = null
        var isOffline = false
        startLock.withLock {
            current = snapshot
            position = currentPosition()
            isOffline = offline
        }
        val snapshot = current ?: return null
        val at = position ?: return null
        if (!isOffline) {
            return nextPosition(snapshot, at)
                ?.takeIf { it != at }
                ?.let { queueItemAt(snapshot, it) }
        }
        downloads.awaitLoaded()
        val target =
            downloadedAtOrAfter(snapshot, at + 1)
                ?: if (repeatMode != RepeatMode.Off) downloadedAtOrAfter(snapshot, 0L) else null
        return target?.takeIf { it != at }?.let { queueItemAt(snapshot, it) }
    }

    suspend fun previousItem(): QueueItem? {
        if (casting) return null
        var current: QueueSnapshot? = null
        var position: Long? = null
        var isOffline = false
        startLock.withLock {
            current = snapshot
            position = currentPosition()
            isOffline = offline
        }
        val snapshot = current ?: return null
        val at = position ?: return null
        if (!isOffline) {
            return previousPosition(snapshot, at)
                ?.takeIf { it != at }
                ?.let { queueItemAt(snapshot, it) }
        }
        downloads.awaitLoaded()
        val target =
            downloadedAtOrBefore(snapshot, at - 1)
                ?: if (repeatMode == RepeatMode.All) downloadedAtOrBefore(snapshot, snapshot.size - 1) else null
        return target?.takeIf { it != at }?.let { queueItemAt(snapshot, it) }
    }

    internal fun currentPlaybackIntent(): Long = playbackCommandVersion

    private fun play(
        entries: List<QueueEntry>,
        startPosition: Long,
        disableShuffle: Boolean = false,
        origin: QueueEntry? = null,
        sourceLabel: String? = null,
    ) {
        playbackCommandVersion++
        unplayableRun = 0
        if (player == null && !casting) {
            pendingPlay = PendingPlay(entries, startPosition, disableShuffle, origin, sourceLabel)
            connect()
            return
        }
        scope.launch { start(entries, startPosition, disableShuffle, origin, sourceLabel) }
    }

    private suspend fun start(
        entries: List<QueueEntry>,
        startPosition: Long,
        disableShuffle: Boolean = false,
        origin: QueueEntry? = null,
        sourceLabel: String? = null,
    ) = startLock.withLock {
        if (casting) {
            playOnSpeaker(entries, fallback = { play(entries, startPosition, disableShuffle, origin, sourceLabel) }) { queueId, queue ->
                castQueuePlayback.start(this, queueId, entries, startPosition, shuffle = !disableShuffle && queue?.shuffleEnabled == true)
            }
            return@withLock
        }
        startLocal(entries, startPosition, disableShuffle, origin, sourceLabel)
    }

    private suspend fun startLocal(
        entries: List<QueueEntry>,
        startPosition: Long,
        disableShuffle: Boolean = false,
        origin: QueueEntry? = null,
        sourceLabel: String? = null,
        publish: ((PlaybackWindow) -> Unit)? = null,
    ) {
        if (!canStartLibraryEntry(entries.singleOrNull())) return
        windowJob?.cancel()
        windowStart = 0
        windowEnd = -1
        lastEdit = null
        endedHandled = false
        val modes = queueRepository.modes()
        shuffleEnabled = !disableShuffle && modes.shuffle
        repeatMode = modes.repeat.toRepeatMode()
        player?.setRepeatOne(repeatMode == RepeatMode.One)
        queueRepository.replace(entries, sourceLabel = sourceLabel ?: sourceLabelFor(entries, origin))
        val snapshot = queueRepository.snapshot()
        this.snapshot = snapshot
        queueSourceId = entries.firstOrNull()?.sourceId
        if (snapshot.size == 0L) {
            stopLocked()
            return
        }
        val start = startPosition.coerceIn(0, snapshot.contextSize - 1)
        val position =
            if (shuffleEnabled) {
                queueRepository.setShuffle(pinnedSeed(snapshot.contextSize, start))
                0L
            } else {
                start
            }
        queueRepository.setCursor(position)
        this.snapshot = readSnapshot()
        loadWindow(position, autoplay = publish == null, playlistStart = entries.singleOrNull(), publish = publish)
    }

    private suspend fun canStartLibraryEntry(entry: QueueEntry?): Boolean {
        if (entry == null || entry.kind != QueueKind.Library) return true
        return sourceRepository.activeSourceIdOnce() == entry.sourceId && queueRepository.hasLibrarySongs(entry)
    }

    private suspend fun restore(onConnect: Boolean = false) =
        startLock.withLock {
            if (onConnect && connected.value) return@withLock
            val autoplay = handBackPlaybackIntent == playbackCommandVersion
            handBackPlaybackIntent = null
            restoreLocked(autoplay)
        }

    private suspend fun restoreLocked(
        autoplay: Boolean,
        publish: ((PlaybackWindow) -> Unit)? = null,
    ) {
        if (casting) return
        autoplayPreference?.first()?.let { autoplayEnabled = it }
        windowJob?.cancel()
        windowStart = 0
        windowEnd = -1
        endedHandled = false
        val modes = queueRepository.modes()
        shuffleEnabled = modes.shuffle
        repeatMode = modes.repeat.toRepeatMode()
        player?.setRepeatOne(repeatMode == RepeatMode.One)
        // A song left to finish after its library was hidden is not resumed.
        queueRepository.dropFinishing()
        var snapshot = queueRepository.snapshot()
        if (shuffleEnabled && !snapshot.shuffled && snapshot.contextSize > 0L) {
            val start = snapshot.anchorContextPlay(queueRepository.cursor()).coerceIn(0, snapshot.contextSize - 1)
            val flat = snapshot.flatContext(start) ?: start
            queueRepository.setShuffle(pinnedSeed(snapshot.contextSize, flat))
            queueRepository.setCursor(0)
            snapshot = queueRepository.snapshot()
        } else if (!snapshot.shuffled) {
            shuffleEnabled = false
        }
        updateQueueKind()
        this.snapshot = snapshot
        val queueSourceId =
            snapshot.entries
                .firstOrNull()
                ?.entry
                ?.sourceId
        val activeId = sourceRepository.activeSourceIdOnce()
        if (snapshot.size == 0L || (queueSourceId != null && activeId != null && queueSourceId != activeId)) {
            stopLocked()
            return
        }
        this.queueSourceId = queueSourceId
        var savedPositionMs = queueRepository.cursorPositionMs().coerceAtLeast(0)
        val savedSongId = queueRepository.positionSongId()
        val cursor = queueRepository.cursor().coerceIn(0, snapshot.size - 1)
        val anchor = queueRepository.reanchorFor(snapshot, cursor)
        if (anchor.changed) {
            snapshot = queueRepository.snapshot()
            this.snapshot = snapshot
            queueRepository.setCursor(anchor.position)
            queueRepository.setPosition(savedPositionMs, savedSongId)
        }
        var start = anchor.position
        if (savedSongId != null) {
            // A sync may have added or removed songs since the save, shifting positions. Find the saved
            // song near the cursor; if it is gone, resume the track now at the cursor from its start.
            val found = restoredSongPosition(snapshot, start, savedSongId)
            if (found == null) {
                Log.i("playback", "restore: saved song $savedSongId is gone; starting the next track")
                savedPositionMs = 0
                queueRepository.setPosition(0, null)
            } else if (found != start) {
                start = found
                queueRepository.setCursor(found)
                queueRepository.setPosition(savedPositionMs, savedSongId)
            }
        }
        lastSavedPositionMs = savedPositionMs
        if (offlineByNetwork) {
            // The network may only be missing for a moment (a process started in the background sees it late), so
            // the saved song keeps its place among the downloaded songs instead of the queue being dropped.
            queueRepository
                .itemAt(snapshot, start)
                ?.song
                ?.id
                ?.let { keptStream = start to it }
        }
        loadWindow(start, autoplay = autoplay, startPositionMs = savedPositionMs, publish = publish)
        if (!refillActive) {
            truncateAutoplayLocked()
            refresh()
        }
    }

    /** The position of [songId] closest to [cursor] within one bounded window, or null when it is not there. */
    private suspend fun restoredSongPosition(
        snapshot: QueueSnapshot,
        cursor: Long,
        songId: String,
    ): Long? =
        queueRepository
            .window(snapshot, cursor, QUEUE_WINDOW_RADIUS)
            .filter { it.item.song.id == songId }
            .minByOrNull { abs(it.position - cursor) }
            ?.position

    private suspend fun stop() = startLock.withLock { stopLocked() }

    private fun stopLocked() {
        autoplayJob?.cancel()
        autoplayAttempt = null
        playbackIntentVersion++
        networkRetry = null
        windowJob?.cancel()
        waitingIndicator.reset()
        stallJob?.cancel()
        stallJob = null
        stalled = false
        snapshot = null
        queueSourceId = null
        windowStart = 0
        windowEnd = -1
        windowPositions = LongArray(0)
        windowFiltered = false
        keptStream = null
        lastPosition = null
        lastEdit = null
        player?.run {
            stop()
            clear()
        }
        _state.value = PlaybackState()
        _positionMs.value = 0L
        stopPositionTicker()
    }

    private suspend fun loadWindow(
        position: Long,
        autoplay: Boolean,
        startPositionMs: Long = 0,
        playlistStart: QueueEntry? = null,
        publish: ((PlaybackWindow) -> Unit)? = null,
        autoplayAllowed: () -> Boolean = { true },
    ) {
        networkRetry = null
        val player = player ?: return
        val snapshot = snapshot ?: return
        downloads.awaitLoaded()
        val requested =
            if (offline && keptStream?.first != position) {
                downloadedAtOrAfter(snapshot, position) ?: downloadedAtOrBefore(snapshot, position - 1) ?: run {
                    stopLocked()
                    return
                }
            } else {
                position
            }
        val raw = queueRepository.window(snapshot, requested, QUEUE_WINDOW_RADIUS)
        val window = if (offline) raw.filter(::playableOffline) else raw
        if (window.isEmpty()) {
            stopLocked()
            return
        }
        var startIndex = window.indexOfFirst { it.position == requested }
        if (startIndex < 0) {
            startIndex = window.indexOfFirst { it.position > requested }
            if (startIndex < 0) startIndex = window.lastIndex
        }
        val actual = window[startIndex].position
        windowPositions = LongArray(window.size) { window[it].position }
        windowFiltered = offline
        windowStart = window.first().position
        windowEnd = window.last().position
        lastPosition = actual
        if (actual != requested) queueRepository.setCursor(actual)
        val plan = PlaybackWindow(window.map { it.playerItem(snapshot) }, startIndex, startPositionMs)
        updating = true
        try {
            if (publish == null) {
                player.setWindow(plan.items, plan.startIndex, plan.startPositionMs)
            } else {
                publish(plan)
            }
        } finally {
            updating = false
        }
        if (autoplay && autoplayAllowed()) {
            player.prepare()
            player.play()
            playlistStart?.let { queueRepository.recordPlaylistStart(it) }
        }
        refresh(actual)
    }

    private suspend fun reloadQuality() =
        startLock.withLock {
            if (casting) return@withLock
            val sourceId = queueSourceId
            if (sourceId == null || sourceRepository.activeSourceIdOnce() != sourceId) return@withLock
            reloadWindowLocked()
        }

    fun refreshMediaItems() {
        if (casting) return
        scope.launch {
            startLock.withLock {
                val player = player ?: return@withLock
                val snapshot = snapshot ?: return@withLock
                if (snapshot.size == 0L || player.isEnded) return@withLock
                downloads.awaitLoaded()
                if (offline) {
                    reloadWindowLocked()
                    return@withLock
                }
                val position = (currentPosition() ?: return@withLock).coerceIn(0, snapshot.size - 1)
                val window = queueRepository.window(snapshot, position, QUEUE_WINDOW_RADIUS)
                val uris = player.itemUris()
                if (window.size != player.itemCount || uris.size != window.size) {
                    reloadWindowLocked()
                    return@withLock
                }
                // Only an item whose local file appeared or went away needs rebuilding. Re-setting
                // the whole window would re-prepare the player and audibly pause playback.
                var replaced = false
                window.forEachIndexed { index, entry ->
                    val local = downloads.localUri(entry.item.song.id) != null
                    if (local != (uris[index]?.startsWith(FILE_SCHEME) == true)) {
                        player.replaceItem(index, entry.playerItem(snapshot))
                        replaced = true
                    }
                }
                if (replaced) refresh(position)
            }
        }
    }

    /**
     * Applies a library being hidden or shown to the loaded queue (D21 Q3). The playing song carries on: when its
     * library was hidden it stays as a Finishing entry until playback leaves it. Hidden songs leave the rest of the
     * queue and the player window, which is rebuilt around the playing item without interrupting it. A shuffled
     * queue is re-pinned on the playing song, so its upcoming order is redrawn over the visible songs.
     */
    fun applyLibraryVisibility() = scope.launch { reconcileLibraryVisibility() }

    private suspend fun reconcileLibraryVisibility() =
        startLock.withLock {
            if (casting) return@withLock
            queueRepository.invalidateLibraryCache()
            val player = player ?: return@withLock
            val previous = snapshot ?: return@withLock
            val sourceId = queueSourceId ?: return@withLock
            if (previous.size == 0L || player.itemCount == 0) return@withLock
            val current = currentPosition() ?: return@withLock
            val currentId = player.currentItem?.id ?: return@withLock
            val wasUpNext = previous.isUpNext(current)
            val ids = player.itemIds()
            val anchorId =
                if (wasUpNext) {
                    ids.getOrNull(
                        windowIndexOf(previous.anchorPlay).takeIf { inWindow(previous.anchorPlay) } ?: -1,
                    )
                } else {
                    null
                }
            val following =
                (player.currentIndex + 1 until ids.size).mapNotNull { index ->
                    ids[index].takeUnless { previous.isUpNext(windowPositionAt(index)) }
                }
            val play = previous.anchorContextPlay(current)
            windowJob?.cancel()
            val dropped = queueRepository.dropFinishing()
            var updated = queueRepository.snapshot()
            val hidden = queueRepository.isHidden(sourceId, currentId)
            if (!dropped && !hidden && updated.entries.map { it.length } == previous.entries.map { it.length } &&
                updated.upNext.map { it.length } == previous.upNext.map { it.length }
            ) {
                this.snapshot = readSnapshot()
                return@withLock
            }
            val anchorFlat =
                if (wasUpNext) {
                    if (hidden) queueRepository.insertFinishingUpNext(updated, currentId)
                    anchorId
                        ?.takeUnless { queueRepository.isHidden(sourceId, it) }
                        ?.let { queueRepository.contextIndexOf(updated, it) }
                        ?: previous.upNextAnchor.coerceIn(-1L, updated.contextSize - 1)
                } else if (hidden) {
                    val successor = following.firstOrNull { !queueRepository.isHidden(sourceId, it) }
                    val flat = successor?.let { queueRepository.contextIndexOf(updated, it) } ?: remappedFlat(previous, updated, play)
                    queueRepository.insertFinishing(updated, flat, currentId)
                    flat
                } else {
                    queueRepository.contextIndexOf(updated, currentId) ?: remappedFlat(previous, updated, play)
                }
            updated = queueRepository.snapshot()
            if (shuffleEnabled && updated.contextSize > 0L) {
                queueRepository.setShuffle(if (anchorFlat >= 0L) pinnedSeed(updated.contextSize, anchorFlat) else Random.nextLong())
            }
            queueRepository.setUpNextAnchor(anchorFlat)
            updated = readSnapshot()
            this.snapshot = updated
            lastEdit = null
            layoutVersion++
            if (updated.size == 0L) {
                stopLocked()
                return@withLock
            }
            val position =
                when {
                    wasUpNext && hidden -> updated.anchorPlay + 1
                    wasUpNext -> queueRepository.combinedIndexOf(updated, currentId)
                    else -> updated.playContext(anchorFlat)?.let(updated::combined)
                }?.coerceIn(0, updated.size - 1) ?: 0L
            queueRepository.setCursor(position)
            queueRepository.setPosition(player.currentPositionMs, currentId)
            keptStream = keptStream?.takeIf { it.second == currentId }?.let { position to currentId }
            lastPosition = position
            rebuildWindow(queueRepository.window(updated, position, QUEUE_WINDOW_RADIUS), position)
            refresh(position)
        }

    /**
     * Where unshuffled context index [play] of [previous] lands in [updated], counted from the start of the same
     * entry. Used only when no song id locates it; hidden songs earlier in that entry make it an approximation.
     */
    private fun remappedFlat(
        previous: QueueSnapshot,
        updated: QueueSnapshot,
        play: Long,
    ): Long {
        val flat = previous.flatContext(play) ?: return updated.contextSize
        var start = 0L
        var index = 0
        for (resolved in previous.entries) {
            val finishing = resolved.entry.kind == QueueKind.Finishing
            if (flat < start + resolved.length) {
                val target = updated.entries.getOrNull(index) ?: return updated.contextSize
                val offset = if (finishing) 0L else (flat - start).coerceAtMost(target.length)
                return updated.entries.take(index).sumOf { it.length } + offset
            }
            start += resolved.length
            if (!finishing) index++
        }
        return updated.contextSize
    }

    private fun windowPositionAt(index: Int): Long =
        if (windowFiltered) windowPositions.getOrNull(index) ?: (windowStart + index) else windowStart + index

    /** Takes the Finishing song out of the queue once playback has left it. */
    private suspend fun consumeFinishing(finishing: Long) =
        startLock.withLock {
            val snapshot = snapshot ?: return@withLock
            if (snapshot.finishingPosition() != finishing) return@withLock
            val current = currentPosition() ?: return@withLock
            if (current == finishing) return@withLock
            queueRepository.removeAt(snapshot, finishing)
            val updated = readSnapshot()
            this.snapshot = updated
            layoutVersion++
            windowJob?.cancel()
            if (updated.size == 0L) return@withLock
            val next = (if (current > finishing) current - 1 else current).coerceIn(0, updated.size - 1)
            queueRepository.setCursor(next)
            lastPosition = next
            rebuildWindow(queueRepository.window(updated, next, QUEUE_WINDOW_RADIUS), next)
            refresh(next)
        }

    private suspend fun reloadWindowLocked() {
        val player = player ?: return
        val snapshot = snapshot ?: return
        if (snapshot.size == 0L) return
        if (player.isEnded) return
        val position = (currentPosition() ?: return).coerceIn(0, snapshot.size - 1)
        val positionMs = player.currentPositionMs
        loadWindow(position, autoplay = player.playWhenReady, startPositionMs = positionMs)
    }

    private fun jumpTo(target: Long) {
        scope.launch {
            startLock.withLock {
                val player = player ?: return@withLock
                var snapshot = readSnapshot()
                if (snapshot.size == 0L) return@withLock
                val anchor = queueRepository.reanchorFor(snapshot, target)
                if (anchor.changed) {
                    snapshot = readSnapshot()
                    layoutVersion++
                }
                this@PlaybackController.snapshot = snapshot
                val current = currentPosition() ?: return@withLock
                val requested = anchor.position.coerceIn(0, snapshot.size - 1)
                downloads.awaitLoaded()
                val dest =
                    if (offline) {
                        downloadedAtOrAfter(snapshot, requested) ?: return@withLock
                    } else {
                        requested
                    }
                val wasEnded = player.isEnded
                if (!anchor.changed && dest == current && !wasEnded) return@withLock
                windowJob?.cancel()
                queueRepository.setCursor(dest)
                if (anchor.changed || !inWindow(dest)) {
                    loadWindow(dest, autoplay = player.playWhenReady || wasEnded)
                    endedHandled = false
                    return@withLock
                }
                lastPosition = dest
                shiftWindowLocked(dest)
                player.ensurePrepared()
                player.seekToIndex(windowIndexOf(dest))
                if (wasEnded) player.play()
                endedHandled = false
                refresh(dest)
            }
        }
    }

    private suspend fun onPositionChanged() {
        if (casting) return
        val player = player ?: return
        val snapshot = snapshot ?: return
        if (snapshot.size == 0L) return
        val position = (currentPosition() ?: return).coerceIn(0, snapshot.size - 1)
        val previous = lastPosition
        lastPosition = position
        if (previous != null && previous != position && snapshot.isUpNext(previous)) {
            consumeUpNext(previous)
            return
        }
        val finishing = snapshot.finishingPosition()
        if (finishing != null && finishing != position) {
            consumeFinishing(finishing)
            return
        }
        if (keptStream != null && keptStream?.first != position) keptStream = null
        lastSavedPositionMs = 0
        queueRepository.setCursor(position)
        refresh(position)
        scheduleWindowShift(position)
    }

    private fun scheduleWindowShift(center: Long) {
        windowJob?.cancel()
        windowJob =
            scope.launch {
                delay(WINDOW_SHIFT_DELAY_MS)
                shiftWindow(center)
                refresh(center)
            }
    }

    private suspend fun shiftWindow(center: Long) = startLock.withLock { shiftWindowLocked(center) }

    private suspend fun shiftWindowLocked(center: Long) {
        val player = player ?: return
        if (offline) {
            lastPosition = center
            return
        }
        val previous = snapshot
        val snapshot = readSnapshot()
        this.snapshot = snapshot
        if (snapshot.size == 0L) return
        if (previous != null && previous.shuffled != snapshot.shuffled) {
            val currentId = player.currentItem?.id
            val position =
                (currentId?.let { queueRepository.combinedIndexOf(snapshot, it) } ?: center)
                    .coerceIn(0, snapshot.size - 1)
            queueRepository.setCursor(position)
            rebuildWindow(queueRepository.window(snapshot, position, QUEUE_WINDOW_RADIUS), position)
            refresh(position)
            return
        }
        val target = center.coerceIn(0, snapshot.size - 1)
        val desiredStart = (target - QUEUE_WINDOW_RADIUS).coerceAtLeast(0)
        val desiredEnd = (target + QUEUE_WINDOW_RADIUS).coerceAtMost(snapshot.size - 1)
        updating = true
        try {
            while (windowStart > desiredStart) {
                val item = queueItemAt(snapshot, windowStart - 1) ?: break
                player.addFirst(item)
                windowStart--
            }
            while (windowStart < desiredStart) {
                player.removeFirst()
                windowStart++
            }
            while (windowEnd < desiredEnd) {
                val item = queueItemAt(snapshot, windowEnd + 1) ?: break
                player.addLast(item)
                windowEnd++
            }
            while (windowEnd > desiredEnd) {
                player.removeLast()
                windowEnd--
            }
        } finally {
            updating = false
        }
        lastPosition = target
    }

    private suspend fun rebuildWindow(
        window: List<QueueWindowItem>,
        position: Long,
    ) {
        val player = player ?: return
        val snapshot = this.snapshot ?: return
        downloads.awaitLoaded()
        val ordered =
            if (offline) window.filter(::playableOffline) else window
        val index = ordered.indexOfFirst { it.position == position }
        if (index < 0) {
            loadWindow(position, autoplay = player.playWhenReady, startPositionMs = player.currentPositionMs)
            return
        }
        // A track downloaded while it was streaming still holds a stream URL; fix the current item's
        // source in place (without resetting the window) so an offline switch can play the local file.
        val current = ordered[index]
        val wantsLocal = downloads.localUri(current.item.song.id) != null
        val isLocal = player.itemUris().getOrNull(player.currentIndex)?.startsWith(FILE_SCHEME) == true
        if (wantsLocal != isLocal) player.replaceItem(player.currentIndex, current.playerItem(snapshot))
        windowPositions = LongArray(ordered.size) { ordered[it].position }
        windowFiltered = offline
        windowStart = ordered.first().position
        windowEnd = ordered.last().position
        lastPosition = position
        updating = true
        try {
            repeat(player.currentIndex) { player.removeFirst() }
            while (player.itemCount > 1) player.removeLast()
            for (i in index - 1 downTo 0) player.addFirst(ordered[i].playerItem(snapshot))
            for (i in index + 1 until ordered.size) player.addLast(ordered[i].playerItem(snapshot))
        } finally {
            updating = false
        }
    }

    private fun playableOffline(item: QueueWindowItem): Boolean =
        downloads.localUri(item.item.song.id) != null ||
            keptStream.let { it != null && it.first == item.position && it.second == item.item.song.id }

    private fun currentPosition(): Long? {
        val player = player ?: return null
        if (player.itemCount == 0) return null
        val index = player.currentIndex
        return if (windowFiltered) windowPositions.getOrNull(index) ?: (windowStart + index) else (windowStart + index)
    }

    private fun windowIndexOf(position: Long): Int =
        if (windowFiltered) {
            windowPositions.indexOf(position)
        } else {
            (position - windowStart).toInt()
        }

    private fun inWindow(position: Long): Boolean =
        if (windowFiltered) {
            windowPositions.contains(position)
        } else {
            position in windowStart..windowEnd
        }

    private suspend fun downloadedAtOrAfter(
        snapshot: QueueSnapshot,
        from: Long,
    ): Long? = downloadedInDirection(snapshot, from, 1L)

    private suspend fun downloadedAtOrBefore(
        snapshot: QueueSnapshot,
        from: Long,
    ): Long? = downloadedInDirection(snapshot, from, -1L)

    private suspend fun downloadedInDirection(
        snapshot: QueueSnapshot,
        from: Long,
        step: Long,
    ): Long? =
        withContext(Dispatchers.IO) {
            var position = from
            var scanned = 0L
            while (position in 0 until snapshot.size && scanned < OFFLINE_SCAN_LIMIT) {
                val songId = queueRepository.itemAt(snapshot, position)?.song?.id
                if (songId != null && downloads.localUri(songId) != null) return@withContext position
                position += step
                scanned++
            }
            null
        }

    private suspend fun reloadForOffline() =
        startLock.withLock {
            if (casting) return@withLock
            val player = player ?: return@withLock
            val snapshot = snapshot ?: return@withLock
            if (snapshot.size == 0L) return@withLock
            downloads.awaitLoaded()
            val current = currentPosition() ?: return@withLock
            if (!offlineByNetwork) keptStream = null
            val currentSongId = queueRepository.itemAt(snapshot, current)?.song?.id
            val currentDownloaded = currentSongId != null && downloads.localUri(currentSongId) != null
            if (offlineByNetwork && !currentDownloaded && currentSongId != null) {
                if (networkRetry == null) {
                    // Still streaming from its buffer: let it play, with only downloaded songs after it.
                    keptStream = current to currentSongId
                } else {
                    // It already failed for want of network: move on to a downloaded song, or wait for the network.
                    keptStream = null
                    val downloaded = downloadedAtOrAfter(snapshot, current) ?: return@withLock
                    windowJob?.cancel()
                    queueRepository.setCursor(downloaded)
                    loadWindow(downloaded, autoplay = player.playWhenReady, startPositionMs = 0)
                    return@withLock
                }
            }
            windowJob?.cancel()
            val target =
                if (offline && keptStream?.first != current) {
                    downloadedAtOrAfter(snapshot, current) ?: run {
                        stopLocked()
                        return@withLock
                    }
                } else {
                    current
                }
            queueRepository.setCursor(target)
            if (target == current) {
                // Keep the playing item in place and only add/remove its neighbours, so a downloaded
                // track does not re-prepare (and audibly gap) when offline mode is toggled.
                rebuildWindow(queueRepository.window(snapshot, target, QUEUE_WINDOW_RADIUS), target)
                refresh(target)
            } else {
                loadWindow(target, autoplay = player.playWhenReady, startPositionMs = 0)
            }
        }

    private fun movedCursor(
        current: Long,
        from: Long,
        to: Long,
    ): Long =
        when {
            from == current -> to
            from < current && to >= current -> current - 1
            from > current && to <= current -> current + 1
            else -> current
        }

    private val playerListener =
        object : PlayerHandle.Listener {
            override fun onTransition() {
                if (casting) return
                endedHandled = false
                if (updating) return
                scope.launch { onPositionChanged() }
            }

            override fun onEvents() {
                if (casting) return
                if (!updating && player?.playWhenReady != true) {
                    playbackIntentVersion++
                    networkRetry = null
                    // Paused from outside the app (notification, headset, swipe-away): keep the spot for Resume.
                    if (positionJob?.isActive == true) savePosition()
                }
                if (player?.isEnded == true) handleEnded() else endedHandled = false
                refresh()
            }

            override fun onError(
                message: UiMessage,
                failure: PlaybackFailure,
            ) {
                if (casting) return
                val player = player
                val sourceId = queueSourceId
                val position = currentPosition()
                val item = player?.currentItem
                networkRetry =
                    if (message.resId == R.string.playback_error_network && !sourceRepository.offline.value &&
                        player?.playWhenReady == true && sourceId != null && position != null && item != null &&
                        player.itemUris().getOrNull(player.currentIndex)?.startsWith(FILE_SCHEME) != true
                    ) {
                        NetworkRetry(sourceId, position, item.id, player.currentPositionMs)
                    } else {
                        null
                    }
                if (networkRetry != null && offlineByNetwork) {
                    // The streamed song ran out of buffer with no network: carry on with the downloaded songs.
                    // The reload drops the kept stream under its lock, so a reload already in flight keeps the song.
                    scope.launch { reloadForOffline() }
                }
                if (failure != PlaybackFailure.Unplayable || !skipUnplayable()) showMessage(message)
                refresh()
            }
        }

    /**
     * Moves past an item that cannot be played, as iOS does for unavailable songs, but only while playback is
     * wanted and only for [MAX_UNPLAYABLE_SKIPS] items in a row, so a queue where nothing plays stops instead of
     * racing through. It never says the song was deleted: that needs the server to confirm it. Returns false
     * when it did nothing, so the caller reports the original error.
     */
    private fun skipUnplayable(): Boolean {
        val player = player ?: return false
        val snapshot = snapshot ?: return false
        val current = currentPosition() ?: return false
        if (!player.playWhenReady || snapshot.size == 0L) return false
        if (!snapshot.isUpNext(current) && nextPosition(snapshot, current) == null) {
            unplayableRun = 0
            return false
        }
        unplayableRun++
        if (unplayableRun > MAX_UNPLAYABLE_SKIPS) {
            unplayableRun = 0
            player.pause()
            showMessage(UiMessage(R.string.playback_unplayable_stopped))
            return true
        }
        if (unplayableRun == 1) {
            showMessage(UiMessage(R.string.playback_unplayable_skipped, listOf(player.currentItem?.title.orEmpty())))
        }
        advance()
        return true
    }

    internal suspend fun retryNetworkPlayback() =
        startLock.withLock {
            if (casting) return@withLock
            val retry = networkRetry ?: return@withLock
            networkRetry = null
            val player = player ?: return@withLock
            val activeSourceId = sourceRepository.activeSourceIdOnce()
            if (offline || !player.playWhenReady || activeSourceId != retry.sourceId || queueSourceId != retry.sourceId ||
                currentPosition() != retry.position || player.currentItem?.id != retry.songId
            ) {
                return@withLock
            }
            windowJob?.cancel()
            endedHandled = false
            val intentVersion = playbackIntentVersion
            loadWindow(
                retry.position,
                autoplay = true,
                startPositionMs = retry.positionMs,
                autoplayAllowed = { playbackIntentVersion == intentVersion && !offline },
            )
        }

    private fun handleEnded() {
        if (endedHandled) return
        endedHandled = true
        if (offline) {
            scope.launch {
                val snapshot = snapshot ?: return@launch
                val current = currentPosition() ?: return@launch
                downloads.awaitLoaded()
                val target =
                    downloadedAtOrAfter(snapshot, current + 1)
                        ?: if (repeatMode == RepeatMode.All) downloadedAtOrAfter(snapshot, 0L) else null
                target?.let { jumpTo(it) }
            }
            return
        }
        if (repeatMode == RepeatMode.All) jumpTo(0)
    }

    private suspend fun updateQueueKind() {
        val label = queueRepository.sourceLabel()
        val collection = label?.let(QueueCollection::fromStored)
        wrappedRadioSeeds = QueueCollection.wrappedRadioSeeds(label)
        builtQueue = collection == QueueCollection.QueueBuilder
        finiteQueue = collection?.finite == true
    }

    private fun Int.toRepeatMode(): RepeatMode = RepeatMode.entries.getOrElse(this) { RepeatMode.Off }

    private suspend fun readSnapshot(): QueueSnapshot {
        val snapshot = queueRepository.snapshot()
        updateQueueKind()
        if (!snapshot.shuffled) {
            if (shuffleEnabled && snapshot.size > 0L) queueRepository.setShuffle(null)
            shuffleEnabled = false
        }
        return snapshot
    }

    private fun QueueWindowItem.playerItem(snapshot: QueueSnapshot): QueueItem =
        item.toQueueItem(albumContext = snapshot.isAlbumContext(position))

    private suspend fun queueItemAt(
        snapshot: QueueSnapshot,
        position: Long,
    ): QueueItem? =
        queueRepository
            .itemAt(snapshot, position)
            ?.toQueueItem(albumContext = snapshot.isAlbumContext(position))

    private fun contextAt(position: Long?): QueueContext? {
        val snapshot = snapshot ?: return null
        val play = position?.let { snapshot.anchorContextPlay(it) } ?: return null
        val entry = snapshot.locateContext(play)?.first ?: return null
        return QueueContext(entry.kind, entry.sourceId, entry.refId)
    }

    private suspend fun sourceLabelFor(
        entries: List<QueueEntry>,
        origin: QueueEntry?,
    ): String? =
        (origin ?: entries.singleOrNull())?.let {
            QueueCollection.forKind(it.kind)?.storedLabel
                ?: queueRepository.sourceName(it.kind, it.sourceId, it.refId)?.let { name -> NamedQueueSource.label(it.kind, name) }
        }

    suspend fun sourceTitle(
        context: QueueContext?,
        resources: Resources,
        generated: Boolean = false,
    ): String? = sourceHeading(context, resources, generated)?.title

    /** Now Playing's type line for the queue's stored source; see [nowPlayingSourceType]. */
    suspend fun nowPlayingSource(
        context: QueueContext?,
        resources: Resources,
        generated: Boolean = false,
    ): String = nowPlayingSourceType(queueRepository.sourceLabel(), context?.kind, generated, resources)

    /**
     * The queue's source for [context]. When [generated], a song autoplay appended after a finite source reads
     * "Similar to …"; endless mixes keep their own name, and an unnamed source has no heading.
     */
    suspend fun sourceHeading(
        context: QueueContext?,
        resources: Resources,
        generated: Boolean = false,
    ): SourceHeading? {
        queueRepository.sourceLabel()?.let { label ->
            val collection = QueueCollection.fromStored(label)
            val name = QueueCollection.displayName(label, resources)
            if (generated && collection?.endless != true) {
                return SourceHeading(resources.getString(R.string.queue_similar_to, name), similar = true)
            }
            return SourceHeading(name)
        }
        if (generated) return null
        return context
            ?.let {
                QueueCollection.forKind(it.kind)?.let { collection -> resources.getString(collection.title) }
                    ?: queueRepository.sourceName(it.kind, it.sourceId, it.refId)
            }?.let { SourceHeading(it) }
    }

    private fun updateBuffering() {
        val player = player
        val retry = networkRetry
        val reason =
            when {
                player?.playWhenReady != true || player.currentItem == null -> null

                retry != null && retry.sourceId == queueSourceId && retry.position == currentPosition() &&
                    retry.songId == player.currentItem?.id -> PlaybackWaiting.Reconnecting

                player.isBuffering && player.currentPositionMs == 0L -> PlaybackWaiting.Preparing

                player.isBuffering -> PlaybackWaiting.Buffering

                else -> null
            }
        waitingIndicator.update(reason, queueSourceId to currentPosition())
        if (player?.isBuffering != true) {
            stallJob?.cancel()
            stallJob = null
            stalled = false
            return
        }
        // A stall is buffering that persists long enough to be a real problem, not a track change.
        if (stallJob?.isActive != true && !stalled) {
            stallJob =
                scope.launch {
                    delay(STALL_WATCHDOG_MS)
                    if (player === this@PlaybackController.player && player.isBuffering && player.playWhenReady) {
                        stalled = true
                        val item = player.currentItem
                        Log.w(
                            "playback",
                            "stalled: buffering for ${STALL_WATCHDOG_MS / 1000}s at ${player.currentPositionMs}ms " +
                                "item id=${item?.id} title=\"${item?.title}\"",
                        )
                    }
                }
        }
    }

    private fun refresh(position: Long? = currentPosition()) {
        if (casting) return
        val player = player ?: return
        // A track that actually plays ends a run of unplayable ones.
        if (player.isPlaying && !player.isIdle && !player.isBuffering) unplayableRun = 0
        updateBuffering()
        val durationMs =
            player.durationMs.takeIf { it > 0 }
                ?: player.currentItem?.durationMs?.takeIf { it > 0 }
                ?: 0L
        _state.value =
            PlaybackState(
                item = player.currentItem,
                context = contextAt(position),
                position = position,
                isBuffering = player.isBuffering && waitingIndicator.value != null,
                waiting = waitingIndicator.value,
                isPlaying = player.playWhenReady && !player.isIdle && !player.isEnded,
                durationMs = durationMs,
                hasNext = true,
                hasPrevious = true,
                shuffle = shuffleEnabled,
                repeat = repeatMode,
                layout = layoutVersion,
                audioEncoding = player.audioEncoding.takeIf { player.currentItem != null },
                playbackOrigin = player.playbackOrigin.takeIf { player.currentItem != null },
                canClearUpcoming = snapshot?.let { position != null && position < it.size - 1 } == true,
                generated = snapshot?.let { position != null && it.isGenerated(position) } == true,
            )
        _positionMs.value = player.currentPositionMs
        scheduleAutoplay(position)
        if (player.isPlaying) startPositionTicker() else stopPositionTicker()
    }

    private fun startPositionTicker() {
        if (positionJob?.isActive == true) return
        positionJob =
            scope.launch {
                while (true) {
                    delay(POSITION_TICK_MS)
                    val player = player ?: break
                    val positionMs = player.currentPositionMs
                    if (player.currentItem?.id == _state.value.item?.id) {
                        _positionMs.value = positionMs
                    }
                    if (positionMs - lastSavedPositionMs >= POSITION_SAVE_INTERVAL_MS || positionMs < lastSavedPositionMs) {
                        lastSavedPositionMs = positionMs
                        queueRepository.setPosition(positionMs, player.currentItem?.id)
                    }
                }
            }
    }

    internal suspend fun savePositionOnTaskRemoval() {
        val player = player ?: return
        val songId = player.currentItem?.id ?: return
        queueRepository.setPosition(player.currentPositionMs, songId)
    }

    private fun savePosition() {
        val player = player ?: return
        val positionMs = player.currentPositionMs
        lastSavedPositionMs = positionMs
        val songId = player.currentItem?.id
        scope.launch { queueRepository.setPosition(positionMs, songId) }
    }

    private fun stopPositionTicker() {
        positionJob?.cancel()
        positionJob = null
    }

    private fun PlayerHandle.ensurePrepared() {
        if (isIdle) prepare()
    }

    private companion object {
        const val POSITION_TICK_MS = 500L
        const val POSITION_SAVE_INTERVAL_MS = 15_000L
        const val RESUME_CONNECT_TIMEOUT_MS = 10_000L
        const val CAST_CONNECT_TIMEOUT_MS = 10_000L
        const val STALL_WATCHDOG_MS = 15_000L
        const val MAX_UNPLAYABLE_SKIPS = 5
        const val QUEUE_WINDOW_RADIUS = 25L
        const val WINDOW_SHIFT_DELAY_MS = 400L
        const val RESTART_THRESHOLD_MS = 3_000L
        const val SEED_PIN_TRIES = 1_000_000
        const val FILE_SCHEME = "file:"

        // The offline scan walks the queue one row at a time to find the next downloaded track, so
        // this caps the work on a sparse queue.
        const val OFFLINE_SCAN_LIMIT = 10_000L
    }
}
