package com.subtracks.playback

import com.subtracks.data.model.QueueEntry
import com.subtracks.data.model.QueueKind
import com.subtracks.data.musicassistant.MaQueueOption
import com.subtracks.data.musicassistant.MusicAssistantApi
import com.subtracks.data.musicassistant.MusicAssistantException
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.QueueSnapshot
import com.subtracks.data.repo.ShuffleState
import kotlin.random.Random

internal class CastQueuePlayback(
    private val queues: QueueRepository,
) {
    suspend fun start(
        api: MusicAssistantApi,
        queueId: String,
        entries: List<QueueEntry>,
        startPosition: Long,
        shuffle: Boolean,
    ) {
        var snapshot = queues.resolveEntries(entries)
        if (snapshot.size == 0L) return
        val album =
            entries.singleOrNull()?.takeIf {
                it.kind == QueueKind.Album && it.rangeStart == null && it.rangeEnd == null
            }
        val start = startPosition.coerceIn(0, snapshot.size - 1)
        if (album != null) {
            val startItem =
                if (start == 0L) {
                    null
                } else {
                    val item = queues.itemAt(snapshot, start) ?: return
                    api.itemByUri(trackUri(item.song.id)).uri?.takeIf { it.isNotBlank() }
                        ?: throw MusicAssistantException.Protocol("Music Assistant did not return a start item URI")
                }
            api.playMedia(
                queueId,
                listOf("opensubsonic://album/${album.refId}"),
                MaQueueOption.Replace,
                startItem,
                shuffle = shuffle && startItem == null,
            )
            return
        }
        if (shuffle) {
            val order = ShuffleState(Random.nextLong(), snapshot.contextSize)
            snapshot = snapshot.copy(shuffle = order)
            val first = if (startPosition < 0) 0 else order.playFor(start)
            send(api, queueId, snapshot, first, snapshot.size, MaQueueOption.Replace)
            if (first > 0) send(api, queueId, snapshot, 0, first, MaQueueOption.Add)
        } else {
            send(api, queueId, snapshot, start, snapshot.size, MaQueueOption.Replace)
        }
    }

    suspend fun enqueue(
        api: MusicAssistantApi,
        queueId: String,
        entry: QueueEntry,
        playNext: Boolean,
    ) {
        val snapshot = queues.resolveEntries(listOf(entry))
        if (playNext) {
            // Each insertion goes immediately after MA's current/buffered item.
            var end = snapshot.size
            while (end > 0) {
                val start = (end - BATCH_SIZE).coerceAtLeast(0)
                send(api, queueId, snapshot, start, end, MaQueueOption.Next)
                end = start
            }
        } else {
            send(api, queueId, snapshot, 0, snapshot.size, MaQueueOption.Add)
        }
    }

    suspend fun transferFromPhone(
        api: MusicAssistantApi,
        queueId: String,
        snapshot: QueueSnapshot,
        start: Long,
        position: Int,
    ) {
        if (!send(api, queueId, snapshot, start, snapshot.size, MaQueueOption.Replace)) {
            throw MusicAssistantException.Protocol("The phone queue contains no playable tracks")
        }
        api.seek(queueId, position)
    }

    private suspend fun send(
        api: MusicAssistantApi,
        queueId: String,
        snapshot: QueueSnapshot,
        from: Long,
        until: Long,
        firstOption: MaQueueOption,
    ): Boolean {
        var sent = false
        var position = from
        var option = firstOption
        while (position < until) {
            val end = (position + BATCH_SIZE).coerceAtMost(until)
            val media = queues.range(snapshot, position, end - 1).map { trackUri(it.item.song.id) }
            if (media.isNotEmpty()) {
                api.playMedia(queueId, media, option, null, if (option == MaQueueOption.Replace) false else null)
                option = MaQueueOption.Add
                sent = true
            }
            position = end
        }
        return sent
    }

    private fun trackUri(id: String) = "opensubsonic://track/$id"

    private companion object {
        const val BATCH_SIZE = 500L
    }
}
