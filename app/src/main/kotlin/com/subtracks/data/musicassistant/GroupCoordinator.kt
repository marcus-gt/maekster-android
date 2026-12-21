package com.subtracks.data.musicassistant

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal fun MaPlayer.canJoin(
    leader: MaPlayer,
    preferred: String?,
): Boolean {
    if (!available || !leader.available || groupMembers.size > 1) return false
    return if (playerId == preferred) {
        (leader.groupMembers + leader.playerId).all { it in canGroupWith }
    } else {
        playerId in leader.canGroupWith
    }
}

internal data class GroupChange(
    val speakerId: String,
    val recovery: Boolean = false,
)

internal data class GroupPlayerUpdate(
    val revision: Long,
    val player: MaPlayer,
)

internal class GroupCoordinator(
    private val updates: StateFlow<Map<String, GroupPlayerUpdate>>,
) {
    private val mutableChange = MutableStateFlow<GroupChange?>(null)
    val change = mutableChange.asStateFlow()

    suspend fun run(
        speakerId: String,
        recover: Boolean = false,
        action: suspend () -> Unit,
    ) {
        val previous = change.value
        if (if (recover) previous != GroupChange(speakerId, recovery = true) else previous != null) return
        if (!mutableChange.compareAndSet(previous, GroupChange(speakerId))) return
        var recovery: GroupChange? = previous
        try {
            action()
            recovery = null
        } catch (timeout: ConfirmationTimeout) {
            recovery = GroupChange(timeout.speakerId, recovery = true)
        } catch (_: MusicAssistantException.Timeout) {
            recovery = GroupChange(speakerId, recovery = true)
        } finally {
            mutableChange.value = recovery
        }
    }

    suspend fun awaitMembers(
        members: List<String>,
        leader: String?,
        afterRevision: Long,
    ) {
        await(members.first(), afterRevision) { snapshot ->
            members.firstOrNull { id ->
                snapshot[id]?.let { it.syncedTo == leader } != true
            }
        }
    }

    suspend fun awaitLeaderRemoval(
        departed: String,
        remaining: List<String>,
        afterRevision: Long,
    ): String {
        var heir: String? = null
        await(remaining.first(), afterRevision) { snapshot ->
            heir = remaining.firstOrNull { id -> snapshot[id]?.let { it.syncedTo == null } == true }
            val leader = heir
            when {
                leader == null -> remaining.first()
                snapshot[departed]?.let { it.syncedTo == null && it.groupMembers.isEmpty() } != true -> departed
                else -> (remaining - leader).firstOrNull { snapshot[it]?.syncedTo != leader }
            }
        }
        return checkNotNull(heir)
    }

    private suspend fun await(
        fallback: String,
        afterRevision: Long,
        unconfirmed: (Map<String, MaPlayer>) -> String?,
    ) {
        fun pending(snapshot: Map<String, GroupPlayerUpdate>): String? =
            unconfirmed(snapshot.filterValues { it.revision > afterRevision }.mapValues { it.value.player })

        val confirmed = withTimeoutOrNull(CONFIRMATION_TIMEOUT_MS) { updates.first { pending(it) == null } }
        if (confirmed == null) throw ConfirmationTimeout(pending(updates.value) ?: fallback)
    }

    private class ConfirmationTimeout(
        val speakerId: String,
    ) : RuntimeException()

    private companion object {
        const val CONFIRMATION_TIMEOUT_MS = 10_000L
    }
}
