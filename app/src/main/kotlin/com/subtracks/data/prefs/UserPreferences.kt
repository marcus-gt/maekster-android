package com.subtracks.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.subtracks.data.audiomuse.QueueBuilderMood
import com.subtracks.data.listenbrainz.ListenBrainzApi
import com.subtracks.data.lyrics.LyricsSource
import com.subtracks.data.mix.QueueBuilderPicks
import com.subtracks.data.mix.QueueBuilderSelection
import com.subtracks.data.net.NetworkMode
import com.subtracks.data.source.DEFAULT_FETCH_CONCURRENCY
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class SortNameMode { SortName, Name, NonLatin }

/** Which colour scheme the app uses. `System` follows the device's dark mode setting. */
enum class ThemeMode { System, Light, Dark }

enum class AlbumSort { Name, Artist, Year, Added, Starred, Frequent, Recent }

enum class ArtistSort { Name, AlbumCount, Starred, Frequent, Recent }

enum class PlaylistSort { Name, Added, Updated, LastUsed }

enum class SongSort { Name, Artist, Album, Added, Recent, Released, Starred }

enum class FavoriteSort(
    val songs: SongSort,
    val albums: AlbumSort,
    val artists: ArtistSort,
) {
    Name(SongSort.Name, AlbumSort.Name, ArtistSort.Name),
    Starred(SongSort.Starred, AlbumSort.Starred, ArtistSort.Starred),
    Recent(SongSort.Recent, AlbumSort.Recent, ArtistSort.Recent),
}

/** Genres and record labels sort by name or by how many albums they cover. */
enum class CollectionSort { Name, AlbumCount }

enum class LibraryListTab(
    val key: String,
    val defaultSort: String,
    val supportsStarred: Boolean,
) {
    Albums("albums", AlbumSort.Name.name, true),
    Artists("artists", ArtistSort.Name.name, true),
    Playlists("playlists", PlaylistSort.Name.name, false),

    // Not "songs": an older Subtracks songs tab stored its own sorts under that key, which must not carry over.
    Songs("library_songs", SongSort.Name.name, true),

    // As on iOS, genres open with the largest first and labels alphabetically.
    Genres("library_genres", CollectionSort.AlbumCount.name, false),
    Labels("library_labels", CollectionSort.Name.name, false),
}

enum class StarredFilter { Any, Starred, NotStarred }

data class ListQuery(
    val sort: String,
    val descending: Boolean = false,
    val starred: StarredFilter = StarredFilter.Any,
    val downloaded: Boolean = false,
)

/** The ListenBrainz account; [tokenCiphertext] is sealed by `CredentialStore`, null when signed out. */
data class ListenBrainzSettings(
    val tokenCiphertext: String? = null,
    val root: String = ListenBrainzApi.DEFAULT_ROOT,
    val username: String? = null,
    val enabled: Boolean = false,
)

data class StreamQuality(
    val maxBitrate: Int = 0,
    val format: String? = null,
) {
    val transcodes: Boolean get() = maxBitrate > 0 || !format.isNullOrEmpty()
}

private val Context.preferences: DataStore<Preferences> by preferencesDataStore("user_prefs")

const val DEFAULT_SYNC_INTERVAL_MINUTES = 24 * 60

const val MIN_REPLAY_GAIN_PREAMP_DB = -15f
const val MAX_REPLAY_GAIN_PREAMP_DB = 15f

enum class SyncMode { Off, WifiOnly, Always }

enum class ReplayGainMode { Off, Track, Album, Auto }

data class ArtworkSeedValue(
    val cacheKey: String,
    val primary: Int,
    val secondary: Int?,
)

/** Key prefixes of the saved Queue Builder picks and of the picks its last queue was built from. */
private const val QUEUE_BUILDER_PICKS = "queue_builder"
private const val QUEUE_BUILDER_BUILT = "queue_builder_built"

/** Key prefix of each Now Playing widget's row, followed by its app widget id. */
private const val NOW_PLAYING_ROW = "now_playing_widget_row_"

class UserPreferences(
    private val store: DataStore<Preferences>,
) {
    fun lyrics(): Flow<LyricsPreferences> =
        store.data.map { prefs ->
            val allowed = prefs[lyricsLrclibKey] ?: LRCLIB_ALLOWED_BY_DEFAULT
            val source = LyricsSource.entries.firstOrNull { it.name == prefs[lyricsSourceKey] } ?: LyricsSource.Auto
            LyricsPreferences(
                source = source.takeUnless { it == LyricsSource.Lrclib && !allowed } ?: LyricsSource.Auto,
                allowLrclib = allowed,
                showCurrentLine = prefs[lyricsPreviewKey] ?: true,
                timingOffsetMs = (prefs[lyricsOffsetKey] ?: 0).coerceIn(-LYRICS_TIMING_OFFSET_LIMIT_MS, LYRICS_TIMING_OFFSET_LIMIT_MS),
            )
        }

    suspend fun setLyricsSource(source: LyricsSource) {
        store.edit { prefs ->
            prefs[lyricsSourceKey] =
                if (source == LyricsSource.Lrclib &&
                    !(prefs[lyricsLrclibKey] ?: LRCLIB_ALLOWED_BY_DEFAULT)
                ) {
                    LyricsSource.Auto.name
                } else {
                    source.name
                }
        }
    }

    suspend fun setLrclibAllowed(allowed: Boolean) {
        store.edit { prefs ->
            prefs[lyricsLrclibKey] = allowed
            if (!allowed && prefs[lyricsSourceKey] == LyricsSource.Lrclib.name) prefs[lyricsSourceKey] = LyricsSource.Auto.name
        }
    }

    suspend fun setShowCurrentLyricLine(show: Boolean) {
        store.edit { it[lyricsPreviewKey] = show }
    }

    suspend fun setLyricsTimingOffsetMs(offset: Int) {
        store.edit { it[lyricsOffsetKey] = offset.coerceIn(-LYRICS_TIMING_OFFSET_LIMIT_MS, LYRICS_TIMING_OFFSET_LIMIT_MS) }
    }

    private val lyricsSourceKey = stringPreferencesKey("lyrics_source")
    private val lyricsLrclibKey = booleanPreferencesKey("lyrics_lrclib_allowed")
    private val lyricsPreviewKey = booleanPreferencesKey("lyrics_current_line")
    private val lyricsOffsetKey = intPreferencesKey("lyrics_offset_ms")

    fun homeLayout(): Flow<HomeLayout> = store.data.map { HomeLayout.decode(it[homeLayoutKey]) }

    suspend fun setHomeLayout(layout: HomeLayout) {
        store.edit { it[homeLayoutKey] = layout.encode() }
    }

    private val homeLayoutKey = stringPreferencesKey("home_layout")

    private val favoriteSortKey = stringPreferencesKey("favorite_sort")

    fun favoriteSort(): Flow<FavoriteSort> =
        store.data.map { prefs -> FavoriteSort.entries.firstOrNull { it.name == prefs[favoriteSortKey] } ?: FavoriteSort.Starred }

    suspend fun setFavoriteSort(sort: FavoriteSort) {
        store.edit { it[favoriteSortKey] = sort.name }
    }

    fun albumsAsList(): Flow<Boolean> = store.data.map { it[albumsAsListKey] ?: false }

    suspend fun setAlbumsAsList(enabled: Boolean) {
        store.edit { it[albumsAsListKey] = enabled }
    }

    private val albumsAsListKey = booleanPreferencesKey("library_albums_as_list")

    fun artistsAsGrid(): Flow<Boolean> = store.data.map { it[artistsAsGridKey] ?: false }

    suspend fun setArtistsAsGrid(enabled: Boolean) {
        store.edit { it[artistsAsGridKey] = enabled }
    }

    private val artistsAsGridKey = booleanPreferencesKey("library_artists_as_grid")

    /** The artist page's discography layout; the grid is the default, independent of the Library's album layout. */
    fun artistAlbumsAsList(): Flow<Boolean> = store.data.map { it[artistAlbumsAsListKey] ?: false }

    suspend fun setArtistAlbumsAsList(enabled: Boolean) {
        store.edit { it[artistAlbumsAsListKey] = enabled }
    }

    private val artistAlbumsAsListKey = booleanPreferencesKey("artist_albums_as_list")

    private val genreAlbumSortKey = stringPreferencesKey("genre_album_sort")

    internal fun genreAlbumSort(): Flow<ListQuery> = store.data.map { decode(it[genreAlbumSortKey], AlbumSort.Year.name) }

    internal suspend fun changeGenreAlbumSort(sort: String) {
        store.edit { prefs ->
            val current = decode(prefs[genreAlbumSortKey], AlbumSort.Year.name)
            val next = if (sort == current.sort) current.copy(descending = !current.descending) else ListQuery(sort)
            prefs[genreAlbumSortKey] = encode(next)
        }
    }

    fun listQuery(tab: LibraryListTab): Flow<ListQuery> = store.data.map { prefs -> decode(prefs[listQueryKey(tab)], tab.defaultSort) }

    suspend fun setListQuery(
        tab: LibraryListTab,
        query: ListQuery,
    ) {
        store.edit { prefs -> prefs[listQueryKey(tab)] = encode(query) }
    }

    fun streamQuality(mode: NetworkMode): Flow<StreamQuality> =
        store.data.map { prefs ->
            prefs[streamQualityKey(mode)]?.let(::decodeStreamQuality) ?: defaultStreamQuality(mode)
        }

    suspend fun setStreamQuality(
        mode: NetworkMode,
        quality: StreamQuality,
    ) {
        store.edit { prefs -> prefs[streamQualityKey(mode)] = encode(quality) }
    }

    fun downloadQuality(): Flow<StreamQuality> =
        store.data.map { prefs -> prefs[downloadQualityKey]?.let(::decodeStreamQuality) ?: StreamQuality() }

    suspend fun setDownloadQuality(quality: StreamQuality) {
        store.edit { prefs -> prefs[downloadQualityKey] = encode(quality) }
    }

    private fun streamQualityKey(mode: NetworkMode) = stringPreferencesKey("stream_quality_${mode.key}")

    private val downloadQualityKey = stringPreferencesKey("download_quality")

    fun downloadOverMetered(): Flow<Boolean> = store.data.map { prefs -> prefs[downloadOverMeteredKey] ?: false }

    suspend fun setDownloadOverMetered(allowed: Boolean) {
        store.edit { prefs -> prefs[downloadOverMeteredKey] = allowed }
    }

    private val downloadOverMeteredKey = booleanPreferencesKey("download_over_metered")

    fun syncConcurrency(): Flow<Int> = store.data.map { prefs -> (prefs[syncConcurrencyKey] ?: DEFAULT_FETCH_CONCURRENCY).coerceAtLeast(1) }

    suspend fun setSyncConcurrency(value: Int) {
        store.edit { prefs -> prefs[syncConcurrencyKey] = value.coerceAtLeast(1) }
    }

    private val syncConcurrencyKey = intPreferencesKey("sync_concurrency")

    fun syncMode(): Flow<SyncMode> =
        store.data.map { prefs ->
            prefs[syncModeKey]?.let { stored -> SyncMode.entries.firstOrNull { it.name == stored } } ?: SyncMode.WifiOnly
        }

    suspend fun setSyncMode(mode: SyncMode) {
        store.edit { prefs -> prefs[syncModeKey] = mode.name }
    }

    private val syncModeKey = stringPreferencesKey("sync_mode")

    fun lastSyncAt(): Flow<Long> = store.data.map { prefs -> prefs[lastSyncAtKey] ?: 0L }

    suspend fun setLastSyncAt(value: Long) {
        store.edit { prefs -> prefs[lastSyncAtKey] = value }
    }

    private val lastSyncAtKey = longPreferencesKey("last_sync_at")

    fun syncIntervalMinutes(): Flow<Int> =
        store.data.map { prefs -> (prefs[syncIntervalKey] ?: DEFAULT_SYNC_INTERVAL_MINUTES).coerceAtLeast(1) }

    suspend fun setSyncIntervalMinutes(value: Int) {
        store.edit { prefs -> prefs[syncIntervalKey] = value.coerceAtLeast(1) }
    }

    private val syncIntervalKey = intPreferencesKey("sync_interval_minutes")

    fun scrobbling(): Flow<Boolean> = store.data.map { prefs -> prefs[scrobblingKey] ?: true }

    suspend fun setScrobbling(enabled: Boolean) {
        store.edit { prefs -> prefs[scrobblingKey] = enabled }
    }

    private val scrobblingKey = booleanPreferencesKey("scrobbling")

    fun musicAssistantSpeaker(): Flow<String?> = store.data.map { it[maSpeakerKey] }.distinctUntilChanged()

    suspend fun setMusicAssistantSpeaker(playerId: String?) {
        store.edit {
            if (it[maSpeakerKey] != playerId) it.writeMusicAssistantIdle(null)
            if (playerId == null) it.remove(maSpeakerKey) else it[maSpeakerKey] = playerId
        }
    }

    internal suspend fun musicAssistantIdle(playerId: String): Pair<String, Long>? {
        val prefs = store.data.first()
        if (prefs[maSpeakerKey] != playerId) return null
        val signature = prefs[maIdleSignatureKey] ?: return null
        val since = prefs[maIdleSinceKey] ?: return null
        return signature to since
    }

    internal suspend fun setMusicAssistantIdle(
        playerId: String,
        checkpoint: Pair<String, Long>?,
    ) {
        store.edit { if (it[maSpeakerKey] == playerId) it.writeMusicAssistantIdle(checkpoint) }
    }

    private fun MutablePreferences.writeMusicAssistantIdle(checkpoint: Pair<String, Long>?) {
        if (checkpoint == null) {
            remove(maIdleSignatureKey)
            remove(maIdleSinceKey)
        } else {
            this[maIdleSignatureKey] = checkpoint.first
            this[maIdleSinceKey] = checkpoint.second
        }
    }

    fun musicAssistant(): Flow<MusicAssistantSettings> =
        store.data
            .map { prefs ->
                MusicAssistantSettings(
                    enabled = prefs[maEnabledKey] ?: false,
                    url = prefs[maUrlKey].orEmpty(),
                    sourceId = prefs[maSourceKey],
                    username = prefs[maUserKey],
                    preferredGroupLeader = prefs[maLeaderKey],
                    tokenCiphertext = prefs[maTokenKey],
                )
            }.distinctUntilChanged()

    suspend fun setMusicAssistantEnabled(enabled: Boolean) {
        store.edit {
            it[maEnabledKey] = enabled
            if (!enabled) {
                it.remove(maSpeakerKey)
                it.writeMusicAssistantIdle(null)
            }
        }
    }

    suspend fun setMusicAssistantAccount(
        url: String,
        sourceId: Long,
        username: String?,
        tokenCiphertext: String,
    ): Boolean {
        var saved = false
        store.edit { prefs ->
            if (prefs[maEnabledKey] == true) {
                if (prefs[maUrlKey] != url || prefs[maSourceKey] != sourceId) {
                    prefs.remove(maLeaderKey)
                    prefs.remove(maSpeakerKey)
                    prefs.writeMusicAssistantIdle(null)
                }
                prefs[maUrlKey] = url
                prefs[maSourceKey] = sourceId
                if (username == null) prefs.remove(maUserKey) else prefs[maUserKey] = username
                prefs[maTokenKey] = tokenCiphertext
                saved = true
            }
        }
        return saved
    }

    suspend fun setMusicAssistantPreferredGroupLeader(playerId: String?) {
        store.edit { prefs ->
            if (playerId == null) prefs.remove(maLeaderKey) else prefs[maLeaderKey] = playerId
        }
    }

    suspend fun rejectMusicAssistantToken(ciphertext: String) {
        store.edit { prefs ->
            if (prefs[maTokenKey] == ciphertext) prefs.remove(maTokenKey)
        }
    }

    suspend fun clearMusicAssistantAccount() {
        store.edit { prefs ->
            prefs[maEnabledKey] = false
            prefs.remove(maUrlKey)
            prefs.remove(maSourceKey)
            prefs.remove(maUserKey)
            prefs.remove(maLeaderKey)
            prefs.remove(maSpeakerKey)
            prefs.writeMusicAssistantIdle(null)
            prefs.remove(maTokenKey)
        }
    }

    private val maEnabledKey = booleanPreferencesKey("music_assistant_enabled")
    private val maUrlKey = stringPreferencesKey("music_assistant_url")
    private val maSourceKey = longPreferencesKey("music_assistant_source")
    private val maUserKey = stringPreferencesKey("music_assistant_username")
    private val maLeaderKey = stringPreferencesKey("music_assistant_preferred_leader")
    private val maSpeakerKey = stringPreferencesKey("ma_selected_speaker")
    private val maIdleSignatureKey = stringPreferencesKey("ma_idle_signature")
    private val maIdleSinceKey = longPreferencesKey("ma_idle_since")
    private val maTokenKey = stringPreferencesKey("music_assistant_token")

    fun listenBrainz(): Flow<ListenBrainzSettings> =
        store.data.map { prefs ->
            ListenBrainzSettings(
                tokenCiphertext = prefs[listenBrainzTokenKey],
                root = prefs[listenBrainzRootKey] ?: ListenBrainzApi.DEFAULT_ROOT,
                username = prefs[listenBrainzUserKey],
                enabled = prefs[listenBrainzEnabledKey] ?: false,
            )
        }

    /** Stores a validated account (the token already sealed) and turns ListenBrainz scrobbling on. */
    suspend fun setListenBrainzAccount(
        tokenCiphertext: String,
        root: String,
        username: String,
    ) {
        store.edit { prefs ->
            prefs[listenBrainzTokenKey] = tokenCiphertext
            prefs[listenBrainzRootKey] = root
            prefs[listenBrainzUserKey] = username
            prefs[listenBrainzEnabledKey] = true
        }
    }

    suspend fun setListenBrainzEnabled(enabled: Boolean) {
        store.edit { prefs -> prefs[listenBrainzEnabledKey] = enabled }
    }

    /** Forgets the token and account; the server address stays for the next sign-in. */
    suspend fun clearListenBrainzAccount() {
        store.edit { prefs ->
            prefs.remove(listenBrainzTokenKey)
            prefs.remove(listenBrainzUserKey)
            prefs[listenBrainzEnabledKey] = false
        }
    }

    private val listenBrainzTokenKey = stringPreferencesKey("listenbrainz_token")
    private val listenBrainzRootKey = stringPreferencesKey("listenbrainz_root")
    private val listenBrainzUserKey = stringPreferencesKey("listenbrainz_username")
    private val listenBrainzEnabledKey = booleanPreferencesKey("listenbrainz_enabled")

    fun replayGainMode(): Flow<ReplayGainMode> =
        store.data.map { prefs ->
            prefs[replayGainModeKey]?.let { stored -> ReplayGainMode.entries.firstOrNull { it.name == stored } } ?: ReplayGainMode.Auto
        }

    suspend fun setReplayGainMode(mode: ReplayGainMode) {
        store.edit { prefs -> prefs[replayGainModeKey] = mode.name }
    }

    private val replayGainModeKey = stringPreferencesKey("replay_gain_mode")

    fun replayGainPreampDb(): Flow<Float> = store.data.map { prefs -> prefs[replayGainPreampKey].sanitizedPreampDb() }

    suspend fun setReplayGainPreampDb(value: Float) {
        store.edit { prefs -> prefs[replayGainPreampKey] = value.sanitizedPreampDb() }
    }

    private fun Float?.sanitizedPreampDb(): Float =
        this?.takeIf { it.isFinite() }?.coerceIn(MIN_REPLAY_GAIN_PREAMP_DB, MAX_REPLAY_GAIN_PREAMP_DB) ?: 0f

    private val replayGainPreampKey = floatPreferencesKey("replay_gain_preamp_db")

    fun discoverLayout(): Flow<DiscoverLayout> = store.data.map { DiscoverLayout.decode(it[discoverLayoutKey]) }

    suspend fun setDiscoverLayout(layout: DiscoverLayout) {
        store.edit { it[discoverLayoutKey] = layout.encode() }
    }

    private val discoverLayoutKey = stringPreferencesKey("discover_layout")

    private val stopMusicOnSwipeAwayKey = booleanPreferencesKey("stop_music_on_swipe_away")

    fun stopMusicOnSwipeAway(): Flow<Boolean> = store.data.map { it[stopMusicOnSwipeAwayKey] ?: true }

    suspend fun setStopMusicOnSwipeAway(enabled: Boolean) {
        store.edit { it[stopMusicOnSwipeAwayKey] = enabled }
    }

    fun autoplaySimilar(): Flow<Boolean> = store.data.map { it[autoplaySimilarKey] ?: false }

    suspend fun setAutoplaySimilar(enabled: Boolean) {
        store.edit { it[autoplaySimilarKey] = enabled }
    }

    private val autoplaySimilarKey = booleanPreferencesKey("autoplay_similar")

    /** Fresh releases from MusicBrainz and Cover Art Archive; a third-party integration, so off until turned on (D10). */
    fun freshReleasesEnabled(): Flow<Boolean> = store.data.map { it[freshReleasesKey] ?: false }

    suspend fun setFreshReleasesEnabled(enabled: Boolean) {
        store.edit { it[freshReleasesKey] = enabled }
    }

    private val freshReleasesKey = booleanPreferencesKey("fresh_releases_enabled")

    /** Photos of recommended artists from MusicBrainz, Wikidata and Wikimedia Commons; off until turned on (D10). */
    fun externalArtistImagesEnabled(): Flow<Boolean> = store.data.map { it[externalArtistImagesKey] ?: false }

    suspend fun setExternalArtistImagesEnabled(enabled: Boolean) {
        store.edit { it[externalArtistImagesKey] = enabled }
    }

    private val externalArtistImagesKey = booleanPreferencesKey("external_artist_images_enabled")

    /** The Queue Builder picks and length for one server; sub-genre keys come from that server's library. */
    fun queueBuilderPicks(sourceId: Long): Flow<QueueBuilderPicks> =
        store.data.map { prefs -> prefs.queueBuilderPicks(QUEUE_BUILDER_PICKS, sourceId) ?: QueueBuilderPicks() }

    suspend fun setQueueBuilderPicks(
        sourceId: Long,
        picks: QueueBuilderPicks,
    ) {
        store.edit {
            it.setQueueBuilderPicks(QUEUE_BUILDER_PICKS, sourceId, picks)
            // Flat genre picks from the first Queue Builder build; main genres and sub-genres replaced them.
            it.remove(stringSetPreferencesKey("queue_builder_genres_$sourceId"))
        }
    }

    /** Each Now Playing widget's row below the player (UX-45), by app widget id, as the row's name. */
    fun nowPlayingWidgetRows(): Flow<Map<Int, String>> =
        store.data
            .map { prefs ->
                prefs
                    .asMap()
                    .entries
                    .mapNotNull { (key, value) ->
                        val id =
                            key.name
                                .takeIf { it.startsWith(NOW_PLAYING_ROW) }
                                ?.removePrefix(NOW_PLAYING_ROW)
                                ?.toIntOrNull()
                        val row = value as? String
                        if (id == null || row == null) null else id to row
                    }.toMap()
            }.distinctUntilChanged()

    suspend fun setNowPlayingWidgetRow(
        appWidgetId: Int,
        row: String,
    ) {
        store.edit { it[stringPreferencesKey(NOW_PLAYING_ROW + appWidgetId)] = row }
    }

    /** Forgets the choices of removed widgets, so a new widget given a reused id starts from the default. */
    suspend fun removeNowPlayingWidgetRows(appWidgetIds: IntArray) {
        store.edit { prefs -> appWidgetIds.forEach { prefs.remove(stringPreferencesKey(NOW_PLAYING_ROW + it)) } }
    }

    /**
     * The picks (as built: only those then available) and length the last Queue Builder queue of a server was built
     * from, or null before the first build. While they still match the picks, the widget's Play continues that queue.
     */
    fun queueBuilderBuiltPicks(sourceId: Long): Flow<QueueBuilderPicks?> =
        store.data.map { prefs -> prefs.queueBuilderPicks(QUEUE_BUILDER_BUILT, sourceId) }

    suspend fun setQueueBuilderBuiltPicks(
        sourceId: Long,
        picks: QueueBuilderPicks,
    ) {
        store.edit { it.setQueueBuilderPicks(QUEUE_BUILDER_BUILT, sourceId, picks) }
    }

    // Null when nothing was saved under [prefix] yet (the length is always written).
    private fun Preferences.queueBuilderPicks(
        prefix: String,
        sourceId: Long,
    ): QueueBuilderPicks? {
        val length = this[queueBuilderLengthKey(prefix, sourceId)]
        if (length == null && prefix != QUEUE_BUILDER_PICKS) return null
        return QueueBuilderPicks(
            selection =
                QueueBuilderSelection(
                    mains = this[queueBuilderMainsKey(prefix, sourceId)].orEmpty(),
                    tags = this[queueBuilderTagsKey(prefix, sourceId)].orEmpty(),
                    decades = this[queueBuilderDecadesKey(prefix, sourceId)].orEmpty().mapNotNull { it.toIntOrNull() }.toSet(),
                    moods =
                        this[queueBuilderMoodsKey(prefix, sourceId)]
                            .orEmpty()
                            .mapNotNullTo(mutableSetOf()) { name -> QueueBuilderMood.entries.firstOrNull { it.wireName == name } },
                ),
            length = QueueBuilderPicks.clampLength(length ?: QueueBuilderPicks.DEFAULT_LENGTH),
        )
    }

    private fun MutablePreferences.setQueueBuilderPicks(
        prefix: String,
        sourceId: Long,
        picks: QueueBuilderPicks,
    ) {
        this[queueBuilderMainsKey(prefix, sourceId)] = picks.selection.mains
        this[queueBuilderTagsKey(prefix, sourceId)] = picks.selection.tags
        this[queueBuilderDecadesKey(prefix, sourceId)] = picks.selection.decades.mapTo(mutableSetOf()) { decade -> decade.toString() }
        this[queueBuilderMoodsKey(prefix, sourceId)] = picks.selection.moods.mapTo(mutableSetOf()) { mood -> mood.wireName }
        this[queueBuilderLengthKey(prefix, sourceId)] = QueueBuilderPicks.clampLength(picks.length)
    }

    private fun queueBuilderMainsKey(
        prefix: String,
        sourceId: Long,
    ) = stringSetPreferencesKey("${prefix}_mains_$sourceId")

    private fun queueBuilderTagsKey(
        prefix: String,
        sourceId: Long,
    ) = stringSetPreferencesKey("${prefix}_tags_$sourceId")

    private fun queueBuilderMoodsKey(
        prefix: String,
        sourceId: Long,
    ) = stringSetPreferencesKey("${prefix}_moods_$sourceId")

    private fun queueBuilderDecadesKey(
        prefix: String,
        sourceId: Long,
    ) = stringSetPreferencesKey("${prefix}_decades_$sourceId")

    private fun queueBuilderLengthKey(
        prefix: String,
        sourceId: Long,
    ) = intPreferencesKey("${prefix}_length_$sourceId")

    fun keepScreenOn(): Flow<Boolean> = store.data.map { prefs -> prefs[keepScreenOnKey] ?: false }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        store.edit { prefs -> prefs[keepScreenOnKey] = enabled }
    }

    private val keepScreenOnKey = booleanPreferencesKey("keep_screen_on")

    fun sortNameMode(): Flow<SortNameMode> =
        store.data.map { prefs ->
            prefs[sortNameModeKey]?.let { stored -> SortNameMode.entries.firstOrNull { it.name == stored } } ?: SortNameMode.Name
        }

    suspend fun setSortNameMode(mode: SortNameMode) {
        store.edit { prefs -> prefs[sortNameModeKey] = mode.name }
    }

    private val sortNameModeKey = stringPreferencesKey("sort_name_mode")

    fun themeMode(): Flow<ThemeMode> =
        store.data.map { prefs ->
            prefs[themeModeKey]?.let { stored -> ThemeMode.entries.firstOrNull { it.name == stored } } ?: ThemeMode.System
        }

    suspend fun setThemeMode(mode: ThemeMode) {
        store.edit { prefs -> prefs[themeModeKey] = mode.name }
    }

    private val themeModeKey = stringPreferencesKey("theme_mode")

    /** Use the wallpaper-derived Material You colours instead of the maekster palette (Android 12 and later). */
    fun materialYou(): Flow<Boolean> = store.data.map { prefs -> prefs[materialYouKey] ?: false }

    suspend fun setMaterialYou(enabled: Boolean) {
        store.edit { prefs -> prefs[materialYouKey] = enabled }
    }

    private val materialYouKey = booleanPreferencesKey("material_you")

    fun offlineMode(): Flow<Boolean> = store.data.map { prefs -> prefs[offlineModeKey] ?: false }

    suspend fun setOfflineMode(enabled: Boolean) {
        store.edit { prefs -> prefs[offlineModeKey] = enabled }
    }

    private val offlineModeKey = booleanPreferencesKey("offline_mode")

    /** Adding a song to a quick playlist also adds it to Favorites; on unless turned off, as on iOS. */
    fun quickPlaylistsAlsoFavorite(): Flow<Boolean> = store.data.map { prefs -> prefs[quickAlsoFavoriteKey] ?: true }

    suspend fun setQuickPlaylistsAlsoFavorite(enabled: Boolean) {
        store.edit { prefs -> prefs[quickAlsoFavoriteKey] = enabled }
    }

    private val quickAlsoFavoriteKey = booleanPreferencesKey("quick_playlists_also_favorite")

    fun verboseLogging(): Flow<Boolean> = store.data.map { prefs -> prefs[verboseLoggingKey] ?: false }

    suspend fun setVerboseLogging(enabled: Boolean) {
        store.edit { prefs -> prefs[verboseLoggingKey] = enabled }
    }

    private val verboseLoggingKey = booleanPreferencesKey("verbose_logging")

    suspend fun lastSeed(): ArtworkSeedValue? {
        val prefs = store.data.first()
        val cacheKey = prefs[lastSeedKey] ?: return null
        val primary = prefs[lastSeedPrimary] ?: return null
        return ArtworkSeedValue(cacheKey, primary, prefs[lastSeedSecondary])
    }

    suspend fun setLastSeed(value: ArtworkSeedValue) {
        store.edit { prefs ->
            prefs[lastSeedKey] = value.cacheKey
            prefs[lastSeedPrimary] = value.primary
            if (value.secondary != null) prefs[lastSeedSecondary] = value.secondary else prefs.remove(lastSeedSecondary)
        }
    }

    private val lastSeedKey = stringPreferencesKey("last_seed_key")
    private val lastSeedPrimary = intPreferencesKey("last_seed_primary")
    private val lastSeedSecondary = intPreferencesKey("last_seed_secondary")

    private fun listQueryKey(tab: LibraryListTab) = stringPreferencesKey("list_query_${tab.key}")

    private fun encode(query: ListQuery) =
        "${query.sort}|${if (query.descending) 1 else 0}|${query.starred.ordinal}|${if (query.downloaded) 1 else 0}"

    private fun encode(quality: StreamQuality) = "${quality.maxBitrate}|${quality.format.orEmpty()}"

    private fun decodeStreamQuality(stored: String): StreamQuality {
        val parts = stored.split("|")
        return StreamQuality(
            maxBitrate = parts.getOrNull(0)?.toIntOrNull() ?: 0,
            format = parts.getOrNull(1)?.takeIf { it.isNotEmpty() },
        )
    }

    private fun defaultStreamQuality(mode: NetworkMode): StreamQuality =
        when (mode) {
            NetworkMode.Wifi -> StreamQuality()
            NetworkMode.Mobile -> StreamQuality(maxBitrate = 192, format = "mp3")
        }

    private fun decode(
        stored: String?,
        defaultSort: String,
    ): ListQuery {
        val parts = stored?.split("|")
        if (parts == null || parts.size < 3) return ListQuery(defaultSort)
        return ListQuery(
            sort = parts[0].ifEmpty { defaultSort },
            descending = parts[1] == "1",
            starred = StarredFilter.entries.getOrElse(parts[2].toIntOrNull() ?: 0) { StarredFilter.Any },
            downloaded = parts.getOrNull(3) == "1",
        )
    }
}

fun createUserPreferences(context: Context): UserPreferences = UserPreferences(context.preferences)
