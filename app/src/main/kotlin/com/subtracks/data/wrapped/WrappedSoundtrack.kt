package com.subtracks.data.wrapped

internal suspend fun <T : Any> wrappedSoundtrack(
    plays: List<WrappedPlay>,
    recap: WrappedRecap,
    resolve: suspend (String) -> T?,
): Map<StorySlide, T> {
    val local = plays.filter { it.trackId.isNotBlank() && !it.trackId.startsWith("lb:track:") }
    val ranked = rankedTrackIds(local)
    val resolved = mutableMapOf<String, T?>()

    suspend fun preview(id: String): T? {
        if (id !in resolved) resolved[id] = resolve(id)
        return resolved[id]
    }
    val first = ranked.firstOrNull { preview(it) != null } ?: return emptyMap()

    suspend fun topFor(matches: (WrappedPlay) -> Boolean): String? =
        rankedTrackIds(local.filter(matches)).firstOrNull { preview(it) != null }

    val picks = mutableMapOf(StorySlide.Track to first, StorySlide.Closing to first)
    recap.topArtists.firstOrNull()?.let { rank -> topFor { it.artistId == rank.id }?.let { picks[StorySlide.Artist] = it } }
    recap.topAlbums.firstOrNull()?.let { rank -> topFor { it.albumId == rank.id }?.let { picks[StorySlide.Album] = it } }
    recap.dominantGenre?.let { genre -> topFor { it.genre == genre }?.let { picks[StorySlide.Genre] = it } }
    val spare = ranked.filterNot { it in picks.values }.iterator()
    for (slide in listOf(StorySlide.Intro, StorySlide.Minutes, StorySlide.Discoveries)) {
        var next: String? = null
        while (next == null && spare.hasNext()) {
            val id = spare.next()
            if (preview(id) != null) next = id
        }
        picks[slide] = next ?: first
    }
    return picks.mapValues { (_, id) -> requireNotNull(resolved[id]) }
}

private fun rankedTrackIds(plays: List<WrappedPlay>): List<String> =
    plays
        .groupBy { it.trackId }
        .entries
        .sortedWith(
            compareByDescending<Map.Entry<String, List<WrappedPlay>>> { it.value.size }
                .thenByDescending { group -> group.value.sumOf { it.effectiveDurationMs } }
                .thenBy { it.key },
        ).map { it.key }
