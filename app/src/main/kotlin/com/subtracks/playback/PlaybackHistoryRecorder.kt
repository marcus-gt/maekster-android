package com.subtracks.playback

import androidx.media3.common.MediaItem
import com.subtracks.data.db.PlayEventDao
import com.subtracks.data.model.PlayEvent
import com.subtracks.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

internal class PlaybackHistoryRecorder(
    private val events: PlayEventDao,
    private val scope: CoroutineScope,
    nowMs: () -> Long = System::currentTimeMillis,
) {
    private var snapshot: Deferred<PlayEvent>? = null
    val tracker = PlaybackOccurrenceTracker(nowMs, ::record, ::start)

    private fun start(
        item: MediaItem,
        startedAtMs: Long,
    ) {
        snapshot?.cancel()
        val event = item.playHistorySnapshot(startedAtMs)
        snapshot =
            event?.let {
                scope.async {
                    event.copy(genre = events.firstGenre(event.sourceId, event.songId))
                }
            }
    }

    private fun record(occurrence: PlaybackOccurrence) {
        val pending = snapshot ?: return
        snapshot = null
        scope.launch {
            try {
                events.insert(pending.await().copy(listenedMs = occurrence.listenedMs))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                Log.w("playback", "failed to save listening history", failure)
            }
        }
    }
}
