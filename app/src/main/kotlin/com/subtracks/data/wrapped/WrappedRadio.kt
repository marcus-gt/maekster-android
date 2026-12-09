package com.subtracks.data.wrapped

import kotlin.math.ln
import kotlin.random.Random

internal suspend fun wrappedRadioTracks(
    playCounts: Map<String, Int>,
    playableIds: suspend (List<String>) -> Set<String>,
    random: Random = Random.Default,
): List<String> {
    val order =
        playCounts.entries
            .map { (id, count) -> id to -ln(1.0 - random.nextDouble()) / count }
            .sortedBy { it.second }
    val tracks = mutableListOf<String>()
    for (batch in order.chunked(100)) {
        val ids = batch.map { it.first }
        val playable = playableIds(ids)
        tracks += ids.filter { it in playable }.take(100 - tracks.size)
        if (tracks.size == 100) break
    }
    return tracks
}
