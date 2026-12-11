package com.subtracks.data.wrapped

import kotlin.math.ln
import kotlin.random.Random

internal const val WRAPPED_RADIO_SEED_LIMIT = 10

internal suspend fun wrappedRadioSeedIds(
    playCounts: Map<String, Int>,
    visibleIds: suspend (List<String>) -> Set<String>,
): List<String> {
    val ranked = playCounts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    return buildList {
        for (batch in ranked.map { it.key }.chunked(100)) {
            val visible = visibleIds(batch)
            addAll(batch.filter { it in visible }.take(WRAPPED_RADIO_SEED_LIMIT - size))
            if (size == WRAPPED_RADIO_SEED_LIMIT) break
        }
    }
}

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
