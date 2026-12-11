package com.subtracks.data.musicassistant

import com.subtracks.data.prefs.MusicAssistantSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.launch

enum class CastConnectionState { Off, Connecting, Connected, Unreachable, NeedsToken }

@OptIn(ExperimentalCoroutinesApi::class)
class CastSession(
    private val api: MusicAssistantApi,
    settings: Flow<MusicAssistantSettings>,
    activeSourceId: Flow<Long?>,
    offline: Flow<Boolean>,
    networkAvailable: Flow<Boolean>,
    private val decryptToken: (String) -> String?,
    scope: CoroutineScope,
    private val access: MusicAssistantConnectionAccess = MusicAssistantConnectionAccess(),
) {
    private data class Configuration(
        val url: String,
        val ciphertext: String?,
    )

    private data class ConnectionRequest(
        val configuration: Configuration?,
        val networkAvailable: Boolean,
        val networkRevision: Int,
    )

    private val foreground = MutableStateFlow(false)
    private val target = MutableStateFlow<String?>(null)
    private val mutableConnection = MutableStateFlow(CastConnectionState.Off)
    val connection = mutableConnection.asStateFlow()
    private val currentPlayers = MutableStateFlow<Map<String, MaPlayer>>(emptyMap())
    private val activeQueue = MutableStateFlow<MaPlayerQueue?>(null)
    val queue = activeQueue.asStateFlow()

    val players =
        currentPlayers
            .transformLatest { snapshot ->
                if (snapshot.isNotEmpty()) delay(PLAYER_UPDATE_DELAY_MS)
                emit(snapshot.values.toList())
            }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        scope.launch {
            val needed =
                combine(foreground, target, access.testing) { visible, speaker, testing ->
                    !testing && (visible || speaker != null)
                }
            val configuration =
                combine(settings, activeSourceId, offline, needed) { saved, sourceId, isOffline, isNeeded ->
                    if (isNeeded && !isOffline && saved.enabled && sourceId != null && saved.sourceId == sourceId &&
                        saved.url.isNotBlank()
                    ) {
                        Configuration(saved.url, saved.tokenCiphertext)
                    } else {
                        null
                    }
                }.distinctUntilChanged()
            var rejectedToken: String? = null
            combine(configuration, networkAvailable.withIndex()) { config, network ->
                ConnectionRequest(config, network.value, network.index)
            }.collectLatest { request ->
                val config = request.configuration
                val token = config?.ciphertext?.let(decryptToken)
                when {
                    config == null -> {
                        mutableConnection.value = CastConnectionState.Off
                    }

                    token.isNullOrBlank() || token == rejectedToken -> {
                        mutableConnection.value = CastConnectionState.NeedsToken
                    }

                    !request.networkAvailable -> {
                        mutableConnection.value = CastConnectionState.Unreachable
                    }

                    else -> {
                        try {
                            access.use { maintainConnection(config.url, token) }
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
        foreground.value = visible
    }

    fun setSpeakerTarget(playerId: String?) {
        target.value = playerId
    }

    private suspend fun maintainConnection(
        url: String,
        token: String,
    ) {
        var backoffMs = INITIAL_BACKOFF_MS
        while (true) {
            mutableConnection.value = CastConnectionState.Connecting
            try {
                readConnection(url, token) { backoffMs = INITIAL_BACKOFF_MS }
            } catch (failure: MusicAssistantException) {
                if (failure is MusicAssistantException.AuthFailed) throw failure
            } finally {
                api.disconnect()
                currentPlayers.value = emptyMap()
                activeQueue.value = null
            }
            mutableConnection.value = CastConnectionState.Unreachable
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private suspend fun readConnection(
        url: String,
        token: String,
        onReady: () -> Unit,
    ) = coroutineScope {
        // Preserve full player events received while players/all is in flight.
        var pendingPlayers: MutableMap<String, MaPlayer?>? = mutableMapOf()
        var queueId: String? = null
        var queueRevision = 0L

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
                            updatePlayer(event.player.playerId, event.player)
                        }

                        is MaEvent.PlayerRemoved -> {
                            updatePlayer(event.playerId, null)
                        }

                        is MaEvent.QueueUpdated -> {
                            if (event.queue.queueId == queueId) {
                                queueRevision++
                                activeQueue.value = event.queue
                            }
                        }

                        else -> {
                            Unit
                        }
                    }
                }
            }
        api.connect(url, token)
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
                        activeQueue.value = null
                        if (id != null) {
                            val revision = queueRevision
                            val queue = api.queue(id)
                            if (revision == queueRevision) activeQueue.value = queue
                        }
                    }
            }
        api.connection.first { it !is MaConnectionState.Connected }
        queues.cancel()
        events.cancel()
    }

    private fun Map<String, MaPlayer>.withPlayer(
        id: String,
        player: MaPlayer?,
    ): Map<String, MaPlayer> = if (player == null) this - id else this + (id to player)

    private companion object {
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
        const val PLAYER_UPDATE_DELAY_MS = 100L
    }
}
