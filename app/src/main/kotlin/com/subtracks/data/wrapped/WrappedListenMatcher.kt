package com.subtracks.data.wrapped

import com.subtracks.data.db.LibraryDao
import com.subtracks.data.listenbrainz.HistoryListen
import com.subtracks.data.model.ArtistRef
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

data class WrappedMatchTitle(
    val id: String,
    val title: String,
    val musicBrainzId: String?,
)

data class WrappedMatchCredits(
    val id: String,
    val artist: String?,
    val artistId: String?,
    val album: String?,
    val artists: List<ArtistRef>,
) {
    internal fun names(): List<String> =
        if (artists.isEmpty()) {
            listOfNotNull(artist ?: "".takeIf { !artistId.isNullOrBlank() })
        } else {
            artists.map { it.name } + listOfNotNull(artist)
        }
}

internal class WrappedListenMatcher(
    private val library: LibraryDao,
) {
    suspend fun plays(
        sourceId: Long,
        listens: List<HistoryListen>,
    ): List<WrappedPlay> =
        withContext(Dispatchers.Default) {
            val identities = listens.map { it.identity() }
            val keys = identities.distinct().associateWith(::MatchKey).values
            val byRecording = keys.filter { it.recordingId != null }.groupBy { it.recordingId }
            val byTitle = keys.groupBy { it.baseTitle }
            val byExactTitle = keys.groupBy { it.title }
            val matches = mutableMapOf<ListenIdentity, Candidate>()
            var after = ""
            while (keys.isNotEmpty()) {
                val page = library.wrappedMatchPage(sourceId, after, PAGE_SIZE)
                if (page.isEmpty()) break
                val titleCandidates =
                    page.mapNotNull { song ->
                        song.musicBrainzId?.lowercase()?.let { id ->
                            byRecording[id].orEmpty().forEach { key -> matches.putIfBetter(key, song.id, 100) }
                        }
                        val loose = byTitle[baseTitle(song.title)].orEmpty()
                        val exact = byExactTitle[normalisedTitle(song.title)].orEmpty()
                        if (loose.isEmpty() && exact.isEmpty()) null else TitleCandidate(song, loose, exact)
                    }
                if (titleCandidates.isNotEmpty()) {
                    val credits = library.wrappedMatchCredits(sourceId, titleCandidates.map { it.song.id }).associateBy { it.id }
                    for ((song, loose, exact) in titleCandidates) {
                        val metadata = credits[song.id] ?: continue
                        val names = metadata.names()
                        val fullCredits = names.map(::normalisedName)
                        for (key in exact) {
                            if (key.fullArtist in fullCredits) matches.putIfBetter(key, song.id, 80)
                        }
                        if (loose.isEmpty()) continue
                        val songArtists = names.flatMap(::creditedNames)
                        for (key in loose) {
                            if ((matches[key.identity]?.score ?: 0) >= 80) continue
                            val score = key.looseScore(song.title, metadata.album, songArtists)
                            if (score > 0) matches.putIfBetter(key, song.id, score)
                        }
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
            listens.mapIndexedNotNull { index, listen ->
                val match = matches[identities[index]]
                if (match == null) {
                    listen.externalPlay()
                } else {
                    visible[match.id]?.let { listen.matchedPlay(it) }
                }
            }
        }

    private fun MutableMap<ListenIdentity, Candidate>.putIfBetter(
        key: MatchKey,
        id: String,
        score: Int,
    ) {
        if (score > (get(key.identity)?.score ?: 0)) put(key.identity, Candidate(id, score))
    }

    private data class TitleCandidate(
        val song: WrappedMatchTitle,
        val loose: List<MatchKey>,
        val exact: List<MatchKey>,
    )

    private data class Candidate(
        val id: String,
        val score: Int,
    )

    private companion object {
        const val PAGE_SIZE = 512
    }
}

private data class ListenIdentity(
    val title: String,
    val artist: String,
    val album: String?,
    val recordingId: String?,
)

private class MatchKey(
    val identity: ListenIdentity,
) {
    val recordingId get() = identity.recordingId
    val baseTitle = baseTitle(identity.title)
    val title = normalisedTitle(identity.title)
    val fullArtist = normalisedName(identity.artist)
    private val artists = creditedNames(identity.artist)
    private val album = identity.album?.let(::baseTitle)
    private val take = TAKE.find(identity.title)?.groupValues?.get(1)

    fun looseScore(
        songTitle: String,
        songAlbum: String?,
        songArtists: List<String>,
    ): Int {
        val artistScore =
            when {
                artists.any { it in songArtists } -> 2
                artists.any { a -> songArtists.any { b -> minOf(a.length, b.length) >= 4 && (a in b || b in a) } } -> 1
                else -> return 0
            }
        val sameAlbum = if (album != null && songAlbum?.let(::baseTitle) == album) 5 else 0
        val sameTake = if (take != null && TAKE.find(songTitle)?.groupValues?.get(1) == take) 2 else 0
        return artistScore * 10 + sameAlbum + sameTake
    }
}

private fun HistoryListen.identity() = ListenIdentity(track.trackName, track.artistName, track.releaseName, recordingId?.lowercase())

private val SUFFIX = Regex("\\s[-–—]\\s")
private val BRACKETS = Regex("""[(\[][^)\]]*[)\]]""")
private val PART = Regex("""\bpt\b""")
private val TAKE = Regex("""\btake\s*(\d+)""", RegexOption.IGNORE_CASE)
private val CREDITS = Regex("""[,;&/]|\s+(?:feat\.?|ft\.?|featuring|with|and|x)\s+""", RegexOption.IGNORE_CASE)

private fun baseTitle(title: String): String {
    val mainTitle = SUFFIX.find(title)?.let { title.substring(0, it.range.first) } ?: title
    return normalisedName(BRACKETS.replace(mainTitle, " ")).replace(PART, "part").replace(" ", "")
}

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
