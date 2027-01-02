package com.subtracks.data.sync

import com.subtracks.data.db.PlayEventDao
import com.subtracks.data.model.PlayEvent

/**
 * Saves a finished cast play to local history, then has Home's recent plays refreshed once Music Assistant has
 * scrobbled it. maekster never scrobbles or sends listens for a cast play itself: Music Assistant does.
 */
internal fun castPlayRecorder(
    history: PlayEventDao,
    sync: SyncManager,
): suspend (PlayEvent) -> Unit =
    { event ->
        history.insert(event.copy(genre = history.firstGenre(event.sourceId, event.songId)))
        sync.refreshRecentPlaysAfterCastPlay()
    }
