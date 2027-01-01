package com.subtracks.data.sync

import com.subtracks.R
import com.subtracks.UiMessage
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.net.connectionErrorMessage
import com.subtracks.data.prefs.SyncMode
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.source.ServerActionSink
import com.subtracks.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * An automatic sync waits about 15 minutes after a failed attempt, even if the app is reopened; manual syncs don't.
 * A minute short of AutoSync's 15-minute poll, so the poll after a failure retries instead of the one after that.
 */
internal const val SYNC_RETRY_AFTER_FAILURE_MS = 14L * 60 * 1000

/** Home refreshes recent plays at most this often. */
internal const val RECENT_PLAYS_MIN_INTERVAL_MS = 60_000L

/** After a cast play is saved, time for Music Assistant to scrobble it to the server before maekster asks. */
internal const val RECENT_PLAYS_AFTER_CAST_MS = 20_000L

sealed interface SyncStatus {
    data object Idle : SyncStatus

    data class Running(
        val silent: Boolean,
    ) : SyncStatus

    data object Success : SyncStatus

    data class Failed(
        val message: UiMessage,
    ) : SyncStatus
}

class SyncManager(
    private val db: SubtracksDatabase,
    private val sourceRepository: SourceRepository,
    private val queueRepository: QueueRepository,
    private val serverActions: ServerActionSink,
    private val preferences: UserPreferences,
    private val showMessage: (UiMessage) -> Unit = {},
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val now: () -> Long = System::currentTimeMillis,
    private val afterCastDelayMs: Long = RECENT_PLAYS_AFTER_CAST_MS,
) {
    private val requests = Channel<Boolean>(Channel.CONFLATED)
    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val status: StateFlow<SyncStatus> = _status

    // A full sync and a recent-plays refresh never write at the same time.
    private val writes = Mutex()

    @Volatile
    private var lastFailureAt: Long? = null

    @Volatile
    private var lastRecentPlaysAt: Long? = null
    private var afterCast: Job? = null

    init {
        scope.launch {
            for (silent in requests) {
                try {
                    runSync(silent)
                } catch (cancellation: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw cancellation
                    _status.value = SyncStatus.Idle
                    Log.w("sync", "sync interrupted", cancellation)
                } catch (failure: Throwable) {
                    _status.value = SyncStatus.Idle
                    Log.w("sync", "unexpected failure", failure)
                }
            }
        }
    }

    fun requestSync(silent: Boolean = false) {
        requests.trySend(silent)
    }

    /** A silent automatic sync; skipped while one runs and for a while after a failed attempt. */
    fun requestAutoSync() {
        if (_status.value is SyncStatus.Running) return
        val failedAt = lastFailureAt
        if (failedAt != null && (now() - failedAt) in 0 until SYNC_RETRY_AFTER_FAILURE_MS) {
            Log.i("sync", "auto-sync waits after a failed attempt (${now() - failedAt}ms ago)")
            return
        }
        requestSync(silent = true)
    }

    /** Home came into view: refresh recent plays, at most once a minute. */
    fun refreshRecentPlays() {
        scope.launch { refreshRecentPlaysNow(throttled = true) }
    }

    /** A cast play was saved: refresh once Music Assistant has had time to scrobble it. Later plays restart the wait. */
    fun refreshRecentPlaysAfterCastPlay() {
        synchronized(this) {
            afterCast?.cancel()
            afterCast =
                scope.launch {
                    delay(afterCastDelayMs)
                    refreshRecentPlaysNow(throttled = false)
                }
        }
    }

    /**
     * Refreshes recent plays unless offline, without a server, with sync mode Off, during a full sync, or (when
     * [throttled]) within a minute of the last refresh. Mobile data is allowed: it is one small request. Failures are
     * logged only. Returns whether it asked the server.
     */
    internal suspend fun refreshRecentPlaysNow(throttled: Boolean): Boolean {
        if (sourceRepository.offline.value || preferences.syncMode().first() == SyncMode.Off) return false
        val time = now()
        val last = lastRecentPlaysAt
        if (throttled && last != null && time - last in 0 until RECENT_PLAYS_MIN_INTERVAL_MS) return false
        if (_status.value is SyncStatus.Running || !writes.tryLock()) return false
        try {
            if (_status.value is SyncStatus.Running) return false
            val source = sourceRepository.activeMusicSource() ?: return false
            lastRecentPlaysAt = time
            val changed = refreshRecentPlays(db, source)
            if (changed > 0) Log.i("sync", "recent plays: $changed albums updated")
            return true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            Log.w("sync", "recent plays refresh failed", failure)
            return true
        } finally {
            writes.unlock()
        }
    }

    private suspend fun runSync(silent: Boolean) {
        if (sourceRepository.offline.value) {
            if (!silent) {
                val offline = UiMessage(R.string.sync_offline)
                showMessage(offline)
                _status.value = SyncStatus.Failed(offline)
            }
            return
        }
        _status.value = SyncStatus.Running(silent)
        val attemptedAt = now()
        val startedAt = System.nanoTime()
        val result =
            writes.withLock { syncOnce(silent, startedAt) }
        if (result is SyncStatus.Success) {
            lastFailureAt = null
            // Only a finished sync counts: a failed or interrupted one must not hold off the next for a whole interval.
            runCatching { preferences.setLastSyncAt(attemptedAt) }
                .onFailure { Log.w("sync", "could not record the sync", it) }
        } else {
            lastFailureAt = attemptedAt
        }
        queueRepository.invalidateLibraryCache()
        _status.value = result
    }

    private suspend fun syncOnce(
        silent: Boolean,
        startedAt: Long,
    ): SyncStatus =
        try {
            val source = sourceRepository.activeMusicSource() ?: throw NoServerException()
            Log.i("sync", "started (source ${source.id})")
            serverActions.flush()
            val summary = SyncService(db, source).sync()
            Log.i(
                "sync",
                "finished in ${elapsedMs(startedAt)}ms: " +
                    "${summary.artists} artists, ${summary.albums} albums, ${summary.songs} songs, " +
                    "${summary.playlists} playlists, ${summary.playlistSongs} playlist tracks, ${summary.pruned} pruned",
            )
            SyncStatus.Success
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            Log.w("sync", "failed after ${elapsedMs(startedAt)}ms", failure)
            val message =
                when (failure) {
                    is NoServerException -> {
                        UiMessage(R.string.error_no_server)
                    }

                    else -> {
                        connectionErrorMessage(failure)
                            ?: UiMessage(R.string.sync_failed_detail, listOf(failure.message ?: ""))
                    }
                }
            if (!silent) showMessage(message)
            SyncStatus.Failed(message)
        }

    private fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000
}

private class NoServerException : IllegalStateException()
