package com.subtracks.data.wrapped

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal enum class StorySlide { Intro, Minutes, Track, Artist, Album, Genre, Discoveries, Closing }

data class WrappedPlay(
    val playedAt: Long,
    val trackId: String,
    val title: String,
    val artistName: String,
    val albumId: String? = null,
    val albumTitle: String? = null,
    val artistId: String? = null,
    val genre: String? = null,
    val listenedMs: Long,
    val trackDurationMs: Long,
) {
    val effectiveDurationMs: Long
        get() = listenedMs.coerceIn(0, trackDurationMs.takeIf { it > 0 } ?: 600_000)
}

data class WrappedRank(
    val id: String,
    val title: String,
    val artistName: String,
    val albumTitle: String?,
    val durationMs: Long,
    val playCount: Int,
    val uniqueTracks: Int,
)

data class WrappedGenre(
    val name: String,
    val share: Double,
)

data class WrappedRecap(
    val listenedMs: Long,
    val playCount: Int,
    val uniqueTracks: Int,
    val uniqueAlbums: Int,
    val uniqueArtists: Int,
    val topTracks: List<WrappedRank>,
    val topAlbums: List<WrappedRank>,
    val topArtists: List<WrappedRank>,
    val dominantGenre: String?,
    val streakDays: Int,
    val first: WrappedPlay?,
    val last: WrappedPlay?,
    val topGenres: List<WrappedGenre> = emptyList(),
)

fun aggregateWrapped(
    plays: Iterable<WrappedPlay>,
    period: WrappedPeriod,
    today: LocalDate,
    zone: ZoneId,
): WrappedRecap {
    val bounds = period.bounds(today, zone)
    val tracks = mutableMapOf<String, WrappedGroup>()
    val albums = mutableMapOf<String, WrappedGroup>()
    val artists = mutableMapOf<String, WrappedGroup>()
    val genres = mutableMapOf<String, Long>()
    val days = mutableSetOf<LocalDate>()
    var first: WrappedPlay? = null
    var last: WrappedPlay? = null
    var listenedMs = 0L
    var playCount = 0

    for (play in plays) {
        if (play.playedAt < bounds.from || play.playedAt >= bounds.until) continue
        val durationMs = play.effectiveDurationMs
        listenedMs += durationMs
        playCount++
        tracks.getOrPut(play.trackId) { WrappedGroup(play.title, play, false) }.add(play, durationMs)
        play.albumId?.let { albums.getOrPut(it) { WrappedGroup(play.albumTitle.orEmpty(), play, true) }.add(play, durationMs) }
        play.artistId?.let { artists.getOrPut(it) { WrappedGroup(play.artistName, play, true) }.add(play, durationMs) }
        play.genre?.takeIf { it.isNotBlank() }?.let { genres[it] = genres.getOrDefault(it, 0L) + durationMs }
        days += Instant.ofEpochSecond(play.playedAt).atZone(zone).toLocalDate()
        if (first == null || play.playedAt < first.playedAt) first = play
        if (last == null || play.playedAt > last.playedAt) last = play
    }

    var streakDays = 0
    var day = bounds.streakEnd
    while (day in days) {
        streakDays++
        day = day.minusDays(1)
    }

    val taggedDuration = genres.values.sum()
    val rankedGenres = genres.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
    return WrappedRecap(
        listenedMs = listenedMs,
        playCount = playCount,
        uniqueTracks = tracks.size,
        uniqueAlbums = albums.size,
        uniqueArtists = artists.size,
        topTracks = tracks.ranked(playsFirst),
        topAlbums = albums.ranked(playsFirst),
        topArtists = artists.ranked(durationFirst),
        dominantGenre = rankedGenres.firstOrNull()?.key,
        streakDays = streakDays,
        first = first,
        last = last,
        topGenres =
            if (taggedDuration > 0) {
                rankedGenres.take(5).map { (name, duration) -> WrappedGenre(name, duration.toDouble() / taggedDuration) }
            } else {
                emptyList()
            },
    )
}

private class WrappedGroup(
    private val title: String,
    private val first: WrappedPlay,
    countUniqueTracks: Boolean,
) {
    private val tracks = if (countUniqueTracks) mutableSetOf<String>() else null
    var count = 0
        private set
    var durationMs = 0L
        private set

    fun add(
        play: WrappedPlay,
        durationMs: Long,
    ) {
        count++
        this.durationMs += durationMs
        tracks?.add(play.trackId)
    }

    fun rank(id: String): WrappedRank = WrappedRank(id, title, first.artistName, first.albumTitle, durationMs, count, tracks?.size ?: 1)
}

private val playsFirst =
    compareByDescending<Map.Entry<String, WrappedGroup>> { it.value.count }
        .thenByDescending { it.value.durationMs }

private val durationFirst =
    compareByDescending<Map.Entry<String, WrappedGroup>> { it.value.durationMs }
        .thenByDescending { it.value.count }

private fun Map<String, WrappedGroup>.ranked(comparator: Comparator<Map.Entry<String, WrappedGroup>>): List<WrappedRank> =
    entries.sortedWith(comparator.thenBy { it.key }).take(10).map { (id, group) -> group.rank(id) }
