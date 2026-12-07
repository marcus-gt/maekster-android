package com.subtracks.data.wrapped

import com.subtracks.data.db.LibraryDao
import com.subtracks.data.listenbrainz.HistoryListen
import com.subtracks.data.listenbrainz.ListenTrack
import com.subtracks.data.model.Song
import com.subtracks.data.musicbrainz.NewReleaseMatching.normalisedName
import com.subtracks.data.musicbrainz.NewReleaseMatching.normalisedTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class WrappedMatch(
    val trackId: String,
    val title: String,
    val artistName: String?,
    val albumId: String?,
    val albumTitle: String?,
    val artistId: String?,
    val durationSeconds: Long?,
    val genre: String?,
)

internal class WrappedListenMatcher(
    private val library: LibraryDao,
) {
    suspend fun plays(
        sourceId: Long,
        listens: List<HistoryListen>,
    ): List<WrappedPlay> =
        withContext(Dispatchers.Default) {
            val keys = listens.map { it.key() }.distinct()
            val byRecording = keys.filter { it.recordingId != null }.groupBy { it.recordingId }
            val byTitle = keys.groupBy { it.baseTitle }
            val byExactTitle = keys.groupBy { it.title }
            val matches = mutableMapOf<MatchKey, Candidate>()
            var after = ""
            while (keys.isNotEmpty()) {
                val page = library.wrappedMatchPage(sourceId, after, PAGE_SIZE)
                if (page.isEmpty()) break
                for (song in page) {
                    song.musicBrainzId?.lowercase()?.let { id ->
                        byRecording[id].orEmpty().forEach { key -> matches.putIfBetter(key, song.id, 100) }
                    }
                    val loose = byTitle[baseTitle(song.title)].orEmpty()
                    val exact = byExactTitle[normalisedTitle(song.title)].orEmpty()
                    if (loose.isEmpty() && exact.isEmpty()) continue
                    val credits = song.artistRefs.map { it.name } + listOfNotNull(song.artist)
                    val fullCredits = credits.map(::normalisedName)
                    for (key in exact) {
                        if (key.fullArtist in fullCredits) matches.putIfBetter(key, song.id, 80)
                    }
                    val artists = credits.flatMap(::creditedNames)
                    for (key in loose) {
                        val score = key.looseScore(song, artists)
                        if (score > 0) matches.putIfBetter(key, song.id, score)
                    }
                }
                after = page.last().id
                if (page.size < PAGE_SIZE) break
            }

            val visible =
                matches.values
                    .map { it.id }
                    .distinct()
                    .chunked(PAGE_SIZE)
                    .flatMap { library.visibleWrappedMatches(sourceId, it) }
                    .associateBy { it.trackId }
            listens.mapNotNull { listen ->
                val match = matches[listen.key()]
                if (match == null) {
                    listen.externalPlay()
                } else {
                    visible[match.id]?.let { listen.matchedPlay(it) }
                }
            }
        }

    private fun MutableMap<MatchKey, Candidate>.putIfBetter(
        key: MatchKey,
        id: String,
        score: Int,
    ) {
        if (score > (get(key)?.score ?: 0)) put(key, Candidate(id, score))
    }

    private data class Candidate(
        val id: String,
        val score: Int,
    )

    private companion object {
        const val PAGE_SIZE = 512
    }
}

private data class MatchKey(
    val track: ListenTrack,
    val recordingId: String?,
) {
    val baseTitle = baseTitle(track.trackName)
    val title = normalisedTitle(track.trackName)
    val fullArtist = normalisedName(track.artistName)
    private val artists = creditedNames(track.artistName)
    private val album = track.releaseName?.let(::baseTitle)
    private val take = TAKE.find(track.trackName)?.groupValues?.get(1)

    fun looseScore(
        song: Song,
        songArtists: List<String>,
    ): Int {
        val artistScore =
            when {
                artists.any { it in songArtists } -> 2
                artists.any { a -> songArtists.any { b -> minOf(a.length, b.length) >= 4 && (a in b || b in a) } } -> 1
                else -> return 0
            }
        val sameAlbum = if (album != null && song.album?.let(::baseTitle) == album) 5 else 0
        val sameTake = if (take != null && TAKE.find(song.title)?.groupValues?.get(1) == take) 2 else 0
        return artistScore * 10 + sameAlbum + sameTake
    }
}

private fun HistoryListen.key() = MatchKey(track.copy(durationMs = null), recordingId?.lowercase())

private val SUFFIX = Regex("\\s[-–—]\\s")
private val BRACKETS = Regex("""[(\[][^)\]]*[)\]]""")
private val PART = Regex("""\bpt\b""")
private val TAKE = Regex("""\btake\s*(\d+)""", RegexOption.IGNORE_CASE)
private val CREDITS = Regex("""[,;&/]|\s+(?:feat\.?|ft\.?|featuring|with|and|x)\s+""", RegexOption.IGNORE_CASE)

private fun baseTitle(title: String): String =
    normalisedName(BRACKETS.replace(SUFFIX.split(title, limit = 2).first(), " "))
        .replace(PART, "part")
        .replace(" ", "")

private fun creditedNames(artist: String): List<String> =
    (listOf(artist) + CREDITS.split(artist)).map(::normalisedName).filter { it.isNotEmpty() }

private fun HistoryListen.externalPlay(): WrappedPlay {
    val artist = normalisedName(track.artistName)
    val length = track.durationMs?.takeIf { it > 0 } ?: 210_000
    return WrappedPlay(
        playedAt = listenedAt,
        trackId = "lb:track:${normalisedTitle(track.trackName)}|$artist",
        title = track.trackName,
        artistName = track.artistName,
        albumId = track.releaseName?.let { "lb:album:${normalisedTitle(it)}|$artist" },
        albumTitle = track.releaseName,
        artistId = "lb:artist:$artist",
        listenedMs = length,
        trackDurationMs = length,
    )
}

private fun HistoryListen.matchedPlay(match: WrappedMatch): WrappedPlay {
    val length = match.durationSeconds?.takeIf { it > 0 }?.times(1000) ?: track.durationMs?.takeIf { it > 0 } ?: 210_000
    return WrappedPlay(
        playedAt = listenedAt,
        trackId = match.trackId,
        title = match.title,
        artistName = match.artistName ?: track.artistName,
        albumId = match.albumId,
        albumTitle = match.albumTitle,
        artistId = match.artistId,
        genre = match.genre,
        listenedMs = length,
        trackDurationMs = length,
    )
}
