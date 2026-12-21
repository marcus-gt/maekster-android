package com.subtracks.data.musicassistant

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun MaPlayer.controllableVolume(group: Boolean): Int? {
    if (!available || !supportsVolume) return null
    if (!group) return volumeLevel
    return groupVolume.takeIf { syncedTo == null && groupMembers.size > 1 }
}

internal fun MaPlayer.canTakeGroupMembers(
    members: List<String>,
    preferredLeader: String?,
): Boolean = members.all { it in canGroupWith && it != preferredLeader }

internal class CastSpeakerControls(
    private val api: MusicAssistantApi,
    private val players: StateFlow<Map<String, MaPlayer>>,
    private val connection: StateFlow<CastConnectionState>,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
) {
    private data class Slider(
        val playerId: String,
        val group: Boolean,
    )

    private val lastDragSend = mutableMapOf<Slider, Long>()
    private val pending = mutableMapOf<Slider, Any>()
    private val commands = Mutex()

    // Called on the main thread. Replace waiting values while a command is in flight.
    fun volume(
        playerId: String,
        group: Boolean,
        level: Int,
        finished: Boolean,
    ) {
        val socket = api.connection.value as? MaConnectionState.Connected ?: return
        if (connection.value != CastConnectionState.Connected || players.value[playerId]?.controllableVolume(group) == null) return

        val slider = Slider(playerId, group)
        val now = nowMs()
        val previous = lastDragSend[slider]
        if (!finished && previous != null && now - previous < DRAG_INTERVAL_MS) return
        if (finished) lastDragSend.remove(slider) else lastDragSend[slider] = now

        val request = Any()
        pending[slider] = request
        dispatch(socket) {
            if (pending[slider] !== request) return@dispatch
            pending.remove(slider)
            if (players.value[playerId]?.controllableVolume(group) == null) return@dispatch
            if (group) setGroupVolume(playerId, level) else setVolume(playerId, level)
        }
    }

    fun mute(
        playerId: String,
        muted: Boolean,
    ) {
        val socket = api.connection.value as? MaConnectionState.Connected ?: return
        dispatch(socket) {
            val player = players.value[playerId]
            if (player?.available == true && player.supportsMute) setMuted(playerId, muted)
        }
    }

    private fun dispatch(
        socket: MaConnectionState.Connected,
        command: suspend MusicAssistantApi.() -> Unit,
    ) {
        scope.launch {
            commands.withLock {
                if (connection.value != CastConnectionState.Connected || api.connection.value !== socket) return@withLock
                try {
                    api.command()
                } catch (_: MusicAssistantException) {
                    // Player events remain the source of truth if a write fails.
                }
            }
        }
    }

    private companion object {
        const val DRAG_INTERVAL_MS = 150L
    }
}
