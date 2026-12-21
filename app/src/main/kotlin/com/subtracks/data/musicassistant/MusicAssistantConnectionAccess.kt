package com.subtracks.data.musicassistant

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Makes the explicit settings probe and the live session mutually exclusive. */
class MusicAssistantConnectionAccess {
    private val socket = Mutex()
    private val probing = MutableStateFlow(false)
    val testing = probing.asStateFlow()

    suspend fun <T> use(block: suspend () -> T): T = socket.withLock { block() }

    // MusicAssistantSettingsRepository serializes calls to probe.
    suspend fun <T> probe(block: suspend () -> T): T {
        probing.value = true
        return try {
            use(block)
        } finally {
            probing.value = false
        }
    }
}
