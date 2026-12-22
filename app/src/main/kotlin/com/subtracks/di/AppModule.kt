package com.subtracks.di

import android.content.Context
import android.os.Environment
import coil3.SingletonImageLoader
import com.subtracks.LauncherShortcutRunner
import com.subtracks.R
import com.subtracks.UiMessage
import com.subtracks.UiMessages
import com.subtracks.data.artistimages.ExternalArtistImages
import com.subtracks.data.artistimages.OkHttpWikidata
import com.subtracks.data.artistimages.Wikidata
import com.subtracks.data.audiomuse.AudioMuseConfiguration
import com.subtracks.data.audiomuse.AudioMuseConnectionTester
import com.subtracks.data.audiomuse.AudioMuseMoodCache
import com.subtracks.data.audiomuse.AudioMuseScoreAccess
import com.subtracks.data.audiomuse.AudioMuseScoreFetcher
import com.subtracks.data.audiomuse.AudioMuseTrackResolver
import com.subtracks.data.audiomuse.MoodRadioBuilder
import com.subtracks.data.audiomuse.SongPathBuilder
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createAndroidDatabase
import com.subtracks.data.download.ArtworkFetcher
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.download.DownloadEngine
import com.subtracks.data.download.DownloadNotifier
import com.subtracks.data.download.OkHttpArtworkFetcher
import com.subtracks.data.download.SystemDownloadEngine
import com.subtracks.data.listenbrainz.ListenBrainzRepository
import com.subtracks.data.listenbrainz.OkHttpListenBrainzApi
import com.subtracks.data.listenbrainz.toListenTrack
import com.subtracks.data.lyrics.LrclibProvider
import com.subtracks.data.lyrics.LyricsCache
import com.subtracks.data.lyrics.LyricsLoader
import com.subtracks.data.lyrics.LyricsProvider
import com.subtracks.data.lyrics.LyricsRepository
import com.subtracks.data.mix.InstantMix
import com.subtracks.data.mix.QueueBuilder
import com.subtracks.data.mix.QueueBuilderMoodBuilder
import com.subtracks.data.mix.SimilarSongs
import com.subtracks.data.mix.SmartShuffle
import com.subtracks.data.model.DownloadList
import com.subtracks.data.model.Song
import com.subtracks.data.musicassistant.CastQueueMapper
import com.subtracks.data.musicassistant.CastSession
import com.subtracks.data.musicassistant.MusicAssistantConnectionAccess
import com.subtracks.data.musicassistant.MusicAssistantSettingsRepository
import com.subtracks.data.musicassistant.OkHttpMusicAssistantApi
import com.subtracks.data.musicbrainz.FreshReleases
import com.subtracks.data.musicbrainz.FreshReleasesRefresher
import com.subtracks.data.musicbrainz.MusicBrainz
import com.subtracks.data.musicbrainz.MusicBrainzRateLimiter
import com.subtracks.data.musicbrainz.OkHttpMusicBrainz
import com.subtracks.data.net.ServerHeaders
import com.subtracks.data.net.isNetworkAvailable
import com.subtracks.data.net.networkAvailable
import com.subtracks.data.net.networkMode
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.prefs.createUserPreferences
import com.subtracks.data.repo.ArtworkSeedRepository
import com.subtracks.data.repo.ArtworkSeedStore
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.LibraryRepository
import com.subtracks.data.repo.NetworkServerActionSink
import com.subtracks.data.repo.PendingServerActionSink
import com.subtracks.data.repo.PlaylistRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.QuickPlaylistRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.security.CredentialStore
import com.subtracks.data.security.KeystoreCredentialStore
import com.subtracks.data.source.ServerActionSink
import com.subtracks.data.source.StarType
import com.subtracks.data.sync.AutoSync
import com.subtracks.data.sync.SyncManager
import com.subtracks.data.sync.SyncNotifier
import com.subtracks.data.wrapped.DeviceWrappedHistory
import com.subtracks.data.wrapped.ListenBrainzHistoryStore
import com.subtracks.data.wrapped.WrappedHistory
import com.subtracks.data.wrapped.WrappedListenMatcher
import com.subtracks.log.Log
import com.subtracks.playback.AutoArtwork
import com.subtracks.playback.InstantMixPlayer
import com.subtracks.playback.MediaSessionConnection
import com.subtracks.playback.MoodRadioPlayer
import com.subtracks.playback.PlaybackController
import com.subtracks.playback.PlayerConnection
import com.subtracks.playback.QueueBuilderPlayer
import com.subtracks.playback.Scrobbler
import com.subtracks.playback.SmartShufflePlayer
import com.subtracks.playback.SongPathPlayer
import com.subtracks.ui.NowPlayingLauncher
import com.subtracks.ui.RootViewModel
import com.subtracks.ui.components.PinMenuViewModel
import com.subtracks.ui.downloads.DownloadsViewModel
import com.subtracks.ui.home.HomeListViewModel
import com.subtracks.ui.home.HomeViewModel
import com.subtracks.ui.library.AlbumDetailViewModel
import com.subtracks.ui.library.ArtistDetailViewModel
import com.subtracks.ui.library.LibraryHubViewModel
import com.subtracks.ui.library.LibraryViewModel
import com.subtracks.ui.library.PlaylistDetailViewModel
import com.subtracks.ui.playback.LyricsViewModel
import com.subtracks.ui.playback.QueueViewModel
import com.subtracks.ui.playback.playingSong
import com.subtracks.ui.playlist.AddToPlaylistRequest
import com.subtracks.ui.playlist.AddToPlaylistViewModel
import com.subtracks.ui.playlist.DeletePlaylistRequest
import com.subtracks.ui.playlist.DeletePlaylistViewModel
import com.subtracks.ui.playlist.QuickPlaylistMenuViewModel
import com.subtracks.ui.playlist.QuickPlaylistPickerViewModel
import com.subtracks.ui.playlist.RenamePlaylistRequest
import com.subtracks.ui.playlist.RenamePlaylistViewModel
import com.subtracks.ui.playlist.SaveQueueViewModel
import com.subtracks.ui.search.SearchViewModel
import com.subtracks.ui.settings.AddSourceViewModel
import com.subtracks.ui.settings.AudioMuseSettingsViewModel
import com.subtracks.ui.settings.CoilArtworkCache
import com.subtracks.ui.settings.ListenBrainzSettingsViewModel
import com.subtracks.ui.settings.MusicAssistantSettingsViewModel
import com.subtracks.ui.settings.QuickPlaylistsSettingsViewModel
import com.subtracks.ui.settings.SettingsViewModel
import com.subtracks.ui.settings.StorageViewModel
import com.subtracks.ui.settings.activeLibraryCounts
import com.subtracks.widget.radioLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.io.File

fun appModule(
    context: Context,
    http: OkHttpClient,
    // The same holder [http] reads in its network interceptor, so SourceRepository's updates reach every request.
    serverHeaders: ServerHeaders,
) = module {
    // Repositories report to the user through this queue; the app shell shows each message as a snackbar.
    val uiMessages = UiMessages()
    val showMessage: (UiMessage) -> Unit = uiMessages::show
    single { uiMessages }
    single { createAndroidDatabase(context) }
    single { DeviceWrappedHistory(get<SubtracksDatabase>().playEventDao()) }
    single { OkHttpListenBrainzApi() }
    single {
        WrappedHistory(
            account = get<ListenBrainzRepository>()::historyAccount,
            history = ListenBrainzHistoryStore(get<OkHttpListenBrainzApi>(), context.cacheDir.resolve("wrapped-listens")),
            match = WrappedListenMatcher(get<SubtracksDatabase>().libraryDao())::plays,
            device = get(),
            canFetch = { !get<UserPreferences>().offlineMode().first() && isNetworkAvailable(context) },
        )
    }
    single { http }
    single { serverHeaders }
    single { createUserPreferences(context) }
    single { CoroutineScope(SupervisorJob() + Dispatchers.Default) }
    single(named("io")) { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    single(named("playback")) { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    single(createdAtStart = true) { get<UserPreferences>().verboseLogging().onEach(Log::setVerbose).launchIn(get()) }
    single<CredentialStore> { KeystoreCredentialStore() }
    single {
        SourceRepository(
            get(),
            get(),
            get(),
            get(),
            credentials = get(),
            serverHeaders = get(),
            networkMode = networkMode(context.applicationContext),
            showMessage = showMessage,
            scope = get(),
        )
    }
    single {
        com.subtracks.data.repo
            .MusicFolderRepository(get())
    }
    single<ServerActionSink> {
        PendingServerActionSink(
            delegate = NetworkServerActionSink(get()),
            db = get(),
            activeSourceId = get<SourceRepository>()::activeSourceIdOnce,
            offline = get<SourceRepository>().offline,
            offlinePreferences = get<UserPreferences>().offlineMode(),
            networkAvailable = networkAvailable(context.applicationContext),
            scope = get(),
        )
    }
    single { LibraryRepository(get(), get(), get(), get(), showMessage, scope = get(named("io"))) }
    single<ArtworkSeedStore> { ArtworkSeedRepository(get()) }
    single { SyncManager(get(), get(), get(), get(), preferences = get(), showMessage = showMessage, scope = get()) }
    single {
        AutoSync(
            preferences = get(),
            networkMode = networkMode(context.applicationContext),
            hasSource = { get<SourceRepository>().activeSourceIdOnce() != null },
            requestSync = { get<SyncManager>().requestSync(silent = true) },
            scope = get(),
        )
    }
    single { QueueRepository(get()) }
    single { ArtworkStore(downloadsRoot(context)) }
    single { AutoArtwork(context.applicationContext, get(), get(), { SingletonImageLoader.get(context.applicationContext) }) }
    single<ArtworkFetcher> { OkHttpArtworkFetcher(get()) }
    single<DownloadEngine> { SystemDownloadEngine(context.applicationContext) }
    single {
        DownloadRepository(
            db = get(),
            sourceRepository = get(),
            engine = get(),
            downloadsDir = downloadsRoot(context),
            artworkStore = get(),
            artworkFetcher = get(),
            showMessage = showMessage,
            dispatcher = Dispatchers.IO,
            scope = get(named("io")),
        ).also { it.start() }
    }
    single(createdAtStart = true) { DownloadNotifier(context.applicationContext, get(), scope = get()).also { it.start() } }
    single(createdAtStart = true) { SyncNotifier(context.applicationContext, get<SyncManager>().status, scope = get()).also { it.start() } }
    single<PlayerConnection> { MediaSessionConnection(context.applicationContext, get(), get()) }
    single {
        val sources = get<SourceRepository>()
        val queues = get<QueueRepository>()
        val dao = get<SubtracksDatabase>().mixDao()
        val mix = InstantMix(dao, SimilarSongs(sources::similarSongs), get())
        val preferences = get<UserPreferences>()
        PlaybackController(
            get(),
            get(),
            get(),
            get(),
            showMessage = showMessage,
            scope = get(named("playback")),
            networkAvailable = networkAvailable(context.applicationContext),
            networkAvailableNow = { isNetworkAvailable(context.applicationContext) },
            autoplayPreference = preferences.autoplaySimilar(),
            castSession = get(),
            castPreferences = preferences,
            autoplayFactory = { enabled ->
                com.subtracks.playback.AutoplayRefill
                    .of(queues, dao, mix, enabled, sources::activeSourceIdOnce)
            },
            // The server's current picks, limited to what the library still offers, as the picker shows them.
            // Moods too, so a mood queue refills by the same picks (cached scores only when offline).
            builtQueueRefill =
                QueueBuilderMoodBuilder
                    .Refill(
                        get(),
                        picks = { preferences.queueBuilderPicks(it).first() },
                        moodsAvailable = {
                            get<AudioMuseConfiguration>()
                                .observe(it)
                                .first()
                                .available
                        },
                    )::invoke,
        )
    }
    single {
        val sources = get<SourceRepository>()
        val library = get<LibraryRepository>()
        ListenBrainzRepository(
            api = get<OkHttpListenBrainzApi>(),
            prefs = get(),
            credentials = get(),
            pending = get<SubtracksDatabase>().pendingListenDao(),
            track = { songId ->
                val sourceId = sources.activeSourceIdOnce()
                sourceId?.let { library.song(it, songId).first() }?.toListenTrack()
            },
        ).also { repository ->
            // Listens queued while offline or before a restart go out once the app is running again.
            get<CoroutineScope>().launch { repository.flush() }
        }
    }
    single(createdAtStart = true) {
        val playback = get<PlaybackController>()
        Scrobbler(
            sink = get(),
            enabled = get<UserPreferences>().scrobbling(),
            scope = get(),
            recordPlay = get<LibraryRepository>()::bumpPlayCounts,
            listens = get<ListenBrainzRepository>(),
        ).also {
            it.attach(playback.state, playback.positionMs) {
                playback.target.value is com.subtracks.playback.PlaybackTarget.Speaker
            }
        }
    }
    single { NowPlayingLauncher() }
    single { com.subtracks.ui.HomeSectionLauncher() }
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
        single {
            com.subtracks.widget.FavoriteSongsWidgetUpdater(
                context.applicationContext,
                get(),
                get(),
                get(),
                get<PlaybackController>().state,
                get(named("io")),
            )
        }
        single {
            com.subtracks.widget.RadioStationsWidgetUpdater(
                context = context.applicationContext,
                sources = get(),
                stationArtists = get<SubtracksDatabase>().mixDao()::stationArtists,
                offline = get<StateFlow<AudioMuseScoreAccess>>(named("audioMuseAccess")).map { it.offline },
                moodsAvailable =
                    com.subtracks.widget.widgetMoodsAvailable(get<StateFlow<AudioMuseScoreAccess>>(named("audioMuseAccess"))) { id ->
                        get<AudioMuseConfiguration>().observe(id).map { it.available }
                    },
                startingMood = get<com.subtracks.widget.NowPlayingWidgetUpdater>().moodStarting,
                playback = get<PlaybackController>().state,
                queueLabel = get<QueueRepository>().sourceLabels(),
                scope = get(named("io")),
            )
        }
        single {
            val playback = get<PlaybackController>()
            val queues = get<QueueRepository>()
            com.subtracks.widget.RadioStationsWidgetCommands(
                activeSourceId = get<SourceRepository>()::activeSourceIdOnce,
                playArtistRadio = get<InstantMixPlayer>()::playArtistRadio,
                showStartingArtist = get<com.subtracks.widget.RadioStationsWidgetUpdater>()::showStartingArtist,
                showMessage = { res -> showWidgetToast(context, res) },
                currentRadio = { sourceId -> playback.state.value.radioLabel(sourceId, queues.sourceLabel()) },
                togglePlayPause = playback::togglePlayPause,
            )
        }
        single {
            val sources = get<SourceRepository>()
            val builder = get<QueueBuilder>()
            com.subtracks.widget.QueueBuilderWidgetUpdater(
                context = context.applicationContext,
                sources = sources,
                content =
                    com.subtracks.widget.queueBuilderWidgetContent(
                        activeSourceId = sources.activeSourceId(),
                        offline =
                            combine(sources.offline, networkAvailable(context.applicationContext)) { offline, connected ->
                                offline || !connected
                            },
                        librarySynced =
                            get<SyncManager>()
                                .status
                                .filter { it == com.subtracks.data.sync.SyncStatus.Success }
                                .map { },
                        index = builder::index,
                        picks = get<UserPreferences>()::queueBuilderPicks,
                        moodsAvailable = { id -> get<AudioMuseConfiguration>().observe(id).map { it.available } },
                        builtPicks = get<UserPreferences>()::queueBuilderBuiltPicks,
                    ),
                scope = get(named("io")),
                playback = get<PlaybackController>().state,
                queueLabel = get<QueueRepository>().sourceLabels(),
            )
        }
        single {
            val preferences = get<UserPreferences>()
            val builder = get<QueueBuilder>()
            val updater = get<com.subtracks.widget.QueueBuilderWidgetUpdater>()
            val downloadedOnly = get<() -> Boolean>(named("mixDownloadedOnly"))
            com.subtracks.widget.QueueBuilderWidgetCommands(
                activeSourceId = get<SourceRepository>()::activeSourceIdOnce,
                picks = { id -> preferences.queueBuilderPicks(id).first() },
                savePicks = preferences::setQueueBuilderPicks,
                index = { id -> updater.shownIndex(id) ?: builder.index(id, downloadedOnly()) },
                moodsAvailable = { id -> get<AudioMuseConfiguration>().observe(id).first().available },
                play = get<QueueBuilderPlayer>()::play,
                showBuilding = updater::showBuilding,
                showMessage = { res -> showWidgetToast(context, res) },
                pause = {
                    val playback = get<PlaybackController>()
                    if (playback.state.value.isPlaying) playback.togglePlayPause()
                },
                resume = { get<PlaybackController>().resume() },
            )
        }
        for (shelf in com.subtracks.widget.AlbumShelf.entries) {
            single(shelf.updaterName) {
                com.subtracks.widget.AlbumShelfWidgetUpdater(
                    context.applicationContext,
                    shelf,
                    get(),
                    get(),
                    get<PlaybackController>().state,
                    get(named("io")),
                )
            }
        }
    }
    single {
        LauncherShortcutRunner(
            activeSourceId = get<SourceRepository>()::activeSourceIdOnce,
            resume = get<PlaybackController>()::resume,
            smartShuffle = get<SmartShufflePlayer>()::play,
            downloadedOnly = get(named("mixDownloadedOnly")),
            openNowPlaying = get<NowPlayingLauncher>()::request,
            showMessage = showMessage,
        )
    }
    single { com.subtracks.widget.NowPlayingWidgetRenderer(context.applicationContext) }
    single(createdAtStart = true) {
        val playback = get<PlaybackController>()
        val sources = get<SourceRepository>()
        val queues = get<QueueRepository>()
        val renderer = get<com.subtracks.widget.NowPlayingWidgetRenderer>()
        val artwork = com.subtracks.widget.WidgetArtwork(context.applicationContext, sources)
        com.subtracks.widget
            .NowPlayingWidgetUpdater(
                state = playback.state,
                savedItem = { com.subtracks.widget.savedQueueItem(queues, sources) },
                artwork = { artwork.load(it) },
                render = renderer::render,
                hasWidgets = renderer::hasWidgets,
                scope = get(named("playback")),
                moodsAvailable =
                    com.subtracks.widget.widgetMoodsAvailable(get<StateFlow<AudioMuseScoreAccess>>(named("audioMuseAccess"))) { id ->
                        get<AudioMuseConfiguration>().observe(id).map { it.available }
                    },
                queueLabel = queues.sourceLabels(),
                // Rows other than moods are Android 12+ only, as the widgets they borrow their taps from (D20).
                rows =
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                        com.subtracks.widget.nowPlayingRows(
                            choices =
                                get<UserPreferences>().nowPlayingWidgetRows().map { rows ->
                                    rows.mapValues {
                                        com.subtracks.widget.NowPlayingWidgetRow
                                            .of(it.value)
                                    }
                                },
                            activeSourceId = sources.activeSourceId(),
                            playback = playback.state,
                            queueLabel = queues.sourceLabels(),
                            sources =
                                com.subtracks.widget.nowPlayingRowSources(
                                    context.applicationContext,
                                    sources,
                                    get(),
                                    get(),
                                    get<SubtracksDatabase>().mixDao()::stationArtists,
                                ),
                        )
                    } else {
                        kotlinx.coroutines.flow.flowOf(com.subtracks.widget.NowPlayingRows())
                    },
            ).also { it.start() }
    }
    single {
        val playback = get<PlaybackController>()
        com.subtracks.widget.NowPlayingWidgetCommands(
            hasItem = { playback.state.value.item != null },
            togglePlayPause = playback::togglePlayPause,
            resume = playback::resume,
            previous = playback::previous,
            next = playback::next,
            refresh = get<com.subtracks.widget.NowPlayingWidgetUpdater>()::refresh,
            playMood = get<MoodRadioPlayer>()::play,
            showStartingMood = get<com.subtracks.widget.NowPlayingWidgetUpdater>()::showStartingMood,
            showMessage = { res -> showWidgetToast(context, res) },
            queueLabel = get<QueueRepository>()::sourceLabel,
        )
    }
    single {
        com.subtracks.data.recommendations.SimilarArtistsCache(
            get<SubtracksDatabase>().similarArtistsCacheDao(),
            get<SourceRepository>()::similarArtists,
        )
    }
    single {
        com.subtracks.data.recommendations.SimilarArtistsRepository(
            get(),
            get<SubtracksDatabase>().libraryDao(),
            get<SourceRepository>()::activeSourceIdOnce,
            get(named("mixDownloadedOnly")),
        )
    }
    single {
        val sources = get<SourceRepository>()
        com.subtracks.data.recommendations.TopSongsRepository(
            get<SubtracksDatabase>().topSongsDao(),
            sources::topSongs,
            sources::activeSourceIdOnce,
        )
    }
    viewModel { params ->
        val sources = get<SourceRepository>()
        val library = get<LibraryRepository>()
        val topSongs = get<com.subtracks.data.recommendations.TopSongsRepository>()
        val playback = get<PlaybackController>()
        val artistId = params.get<String>()
        com.subtracks.ui.library.TopSongsViewModel(
            artistId = artistId,
            artistName = { id ->
                combine(library.artist(id, artistId), library.artistName(id, artistId)) { artist, fromSongs ->
                    artist?.name?.takeIf { it.isNotBlank() } ?: fromSongs
                }
            },
            sources = sources.activeSourceId(),
            offline = combine(sources.offline, networkAvailable(context.applicationContext)) { off, connected -> off || !connected },
            songs = topSongs::songs,
            refresh = topSongs::refresh,
            play = playback::playSongs,
        )
    }
    viewModel { params ->
        val sources = get<SourceRepository>()
        val recommendations = get<com.subtracks.data.recommendations.SimilarArtistsRepository>()
        com.subtracks.ui.library.SimilarArtistsViewModel(
            params.get(),
            sources.activeSourceId(),
            combine(sources.offline, networkAvailable(context.applicationContext)) { off, connected -> off || !connected },
            recommendations::read,
            recommendations::refresh,
            get<UserPreferences>().externalArtistImagesEnabled(),
            autoLoad = params.getOrNull<Boolean>() ?: false,
            photo = get<ExternalArtistImages>()::imageUrl,
        )
    }
    single { SmartShuffle(get<SubtracksDatabase>().mixDao()) }
    single { QueueBuilder(get<SubtracksDatabase>().mixDao()) }
    // What the Android Auto Home offers and starts (AA-03): the phone's own players and Queue Builder state.
    single {
        val preferences = get<UserPreferences>()
        com.subtracks.playback.AutoMixes(
            queueBuilder = get(),
            smartShuffle = get(),
            instantMix = get(),
            moodRadio = get(),
            index = get<QueueBuilder>()::index,
            picks = preferences::queueBuilderPicks,
            builtPicks = preferences::queueBuilderBuiltPicks,
            moodsConfigured = { id -> get<AudioMuseConfiguration>().observe(id).map { it.available } },
        )
    }
    // One limiter for every MusicBrainz feature: together they stay at MusicBrainz' one request per second.
    single { MusicBrainzRateLimiter() }
    single<MusicBrainz> { OkHttpMusicBrainz(get()) }
    single<Wikidata> { OkHttpWikidata() }
    single { ExternalArtistImages(get(), get()) }
    single { FreshReleases(get<SubtracksDatabase>().freshReleaseDao(), get()) }
    single { FreshReleasesRefresher(get(), get<CoroutineScope>(), get<SourceRepository>()::activeSourceIdOnce) }
    viewModel {
        val sources = get<SourceRepository>()
        com.subtracks.ui.discover.FreshReleasesViewModel(
            activeSourceId = sources.activeSourceId(),
            offline =
                combine(
                    sources.offline,
                    networkAvailable(context.applicationContext),
                ) { offline, connected -> offline || !connected },
            preferences = get(),
            feed = get(),
            refresher = get(),
        )
    }
    // Offline mode or no network: mixes may only use downloaded songs.
    single(named("mixDownloadedOnly")) {
        val sources = get<SourceRepository>()
        val appContext = context.applicationContext
        // Asked at the moment a mix is built: a cold-start launcher shortcut asks before any network callback ran.
        val downloadedOnly: () -> Boolean = { sources.offline.value || !isNetworkAvailable(appContext) }
        downloadedOnly
    }
    single {
        SmartShufflePlayer.of(
            mix = get(),
            activeSourceId = get<SourceRepository>()::activeSourceIdOnce,
            downloadedOnly = get(named("mixDownloadedOnly")),
            controller = get(),
        )
    }
    single {
        val sources = get<SourceRepository>()
        InstantMixPlayer.of(
            mix = InstantMix(get<SubtracksDatabase>().mixDao(), SimilarSongs(sources::similarSongs), get()),
            activeSourceId = sources::activeSourceIdOnce,
            downloadedOnly = get(named("mixDownloadedOnly")),
            artistName = { sourceId, artistId ->
                val library = get<SubtracksDatabase>().libraryDao()
                library
                    .artist(sourceId, artistId)
                    .first()
                    ?.name
                    ?.takeIf { it.isNotBlank() }
                    ?: library.artistName(sourceId, artistId).first()
            },
            controller = get(),
        )
    }
    single {
        QueueBuilderPlayer.of(
            builder = get<QueueBuilderMoodBuilder>(),
            activeSourceId = get<SourceRepository>()::activeSourceIdOnce,
            downloadedOnly = get(named("mixDownloadedOnly")),
            controller = get(),
            rememberBuilt = get<UserPreferences>()::setQueueBuilderBuiltPicks,
        )
    }
    viewModel {
        val sources = get<SourceRepository>()
        val player = get<QueueBuilderPlayer>()
        com.subtracks.ui.discover.QueueBuilderViewModel(
            activeSourceId = sources.activeSourceId(),
            offline =
                combine(
                    sources.offline,
                    networkAvailable(context.applicationContext),
                ) { offline, connected -> offline || !connected },
            builder = get(),
            preferences = get(),
            play = player::play,
            showMessage = showMessage,
            moodsAvailable = { id -> get<AudioMuseConfiguration>().observe(id).map { it.available } },
        )
    }
    viewModel {
        val sources = get<SourceRepository>()
        com.subtracks.ui.discover.WrappedViewModel(
            savedState = get(),
            sources = sources,
            history = get(),
            library = get<SubtracksDatabase>().libraryDao(),
            folders = get(),
            online =
                combine(sources.offline, networkAvailable(context.applicationContext)) { offline, connected ->
                    !offline && connected
                },
            moodCache = get(),
            moodFetcher = get(),
            mixes = get<SubtracksDatabase>().mixDao(),
            playback = get(),
            showMessage = showMessage,
        )
    }
    viewModel { PinMenuViewModel(get()) }
    viewModel { RootViewModel(get()) }
    viewModel {
        val sources = get<SourceRepository>()
        com.subtracks.ui.discover.DiscoverViewModel(
            sources,
            get<SubtracksDatabase>().mixDao(),
            combine(sources.offline, networkAvailable(context.applicationContext)) { offline, connected -> offline || !connected },
            get(),
            get(),
            showMessage,
            get(),
            moodsAvailable = { id -> get<AudioMuseConfiguration>().observe(id).map { it.available } },
            playMood = get<MoodRadioPlayer>()::play,
            library = get<SubtracksDatabase>().libraryDao(),
            playback = get(),
            pathPlayer = get(),
        )
    }
    viewModel {
        val player = get<InstantMixPlayer>()
        com.subtracks.ui.components.MixMenuViewModel(
            play = { sourceId, seed -> player.play(seed, expectedSourceId = sourceId) },
            showMessage = showMessage,
        )
    }
    viewModel { LibraryViewModel(get(), get(), get(), get(), get(), get()) }
    viewModel { LibraryHubViewModel(get(), get(), get()) }
    viewModel { HomeViewModel(get(), get(), get(), get(), get()) }
    viewModel { params -> HomeListViewModel(get(), get(), get(), get(), params.get()) }
    viewModel { SearchViewModel(get(), get(), get()) }
    viewModel { SettingsViewModel(get(), get()) }
    viewModel {
        val sources = get<SourceRepository>()
        val libraries = get<com.subtracks.data.repo.MusicFolderRepository>()
        com.subtracks.ui.settings.LibrariesSettingsViewModel(
            activeSource = sources.activeSourceId(),
            activeSourceOnce = sources::activeSourceIdOnce,
            observeFolders = libraries::folders,
            setEnabled = libraries::setEnabled,
            showMessage = showMessage,
            refreshSurfaces = {
                get<PlaybackController>().applyLibraryVisibility()
                get<com.subtracks.widget.NowPlayingWidgetUpdater>().refresh()
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    for (shelf in com.subtracks.widget.AlbumShelf.entries) {
                        get<com.subtracks.widget.AlbumShelfWidgetUpdater>(shelf.updaterName).refresh()
                    }
                    get<com.subtracks.widget.FavoriteSongsWidgetUpdater>().refresh()
                    get<com.subtracks.widget.RadioStationsWidgetUpdater>().refresh()
                    get<com.subtracks.widget.QueueBuilderWidgetUpdater>().refresh()
                }
                get<CoroutineScope>(named("io")).launch { com.subtracks.publishLauncherShortcuts(context.applicationContext) }
            },
        )
    }
    single { MusicAssistantConnectionAccess() }
    single {
        val sources = get<SourceRepository>()
        MusicAssistantSettingsRepository(get(), get(), sources::activeSourceIdOnce, get()) { OkHttpMusicAssistantApi() }
    }
    single {
        val prefs = get<UserPreferences>()
        val history = get<SubtracksDatabase>().playEventDao()
        CastSession(
            api = OkHttpMusicAssistantApi(),
            settings = prefs.musicAssistant(),
            activeSourceId = get<SourceRepository>().activeSourceId(),
            offline = prefs.offlineMode(),
            networkAvailable = networkAvailable(context.applicationContext),
            decryptToken = get<CredentialStore>()::decrypt,
            scope = get(named("playback")),
            mapper =
                CastQueueMapper(get<SubtracksDatabase>().queueDao()::visibleSongs) { sourceId, coverArt ->
                    get<SourceRepository>().coverArtForSource(sourceId, coverArt)
                },
            access = get(),
            savePlay = { event -> history.insert(event.copy(genre = history.firstGenre(event.sourceId, event.songId))) },
        )
    }
    viewModel { MusicAssistantSettingsViewModel(get()) }
    viewModel { ListenBrainzSettingsViewModel(get()) }
    single { AudioMuseConfiguration(get<SubtracksDatabase>().audioMuseConfigDao(), get()) }
    // Denied until the active source and effective connectivity are known.
    single(named("audioMuseAccess")) {
        val sources = get<SourceRepository>()
        combine(sources.activeSourceId(), sources.offline, networkAvailable(context.applicationContext)) { id, offline, connected ->
            AudioMuseScoreAccess(id, offline || !connected)
        }.stateIn(get<CoroutineScope>(), SharingStarted.Eagerly, AudioMuseScoreAccess())
    }
    single {
        AudioMuseTrackResolver(get<SubtracksDatabase>().audioMuseTrackDao(), get<StateFlow<AudioMuseScoreAccess>>(named("audioMuseAccess")))
    }
    single { MoodRadioBuilder(get(), get(), get<StateFlow<AudioMuseScoreAccess>>(named("audioMuseAccess"))) }
    single { AudioMuseMoodCache(get<SubtracksDatabase>().audioMuseScoreDao()) }
    single { AudioMuseScoreFetcher(get(), get(), get<StateFlow<AudioMuseScoreAccess>>(named("audioMuseAccess"))) }
    single { QueueBuilderMoodBuilder(get(), get<AudioMuseScoreFetcher>()::fetch) }
    single { MoodRadioPlayer.of(get(), get<SourceRepository>()::activeSourceIdOnce, get()) }
    single { SongPathBuilder(get(), get(), get<StateFlow<AudioMuseScoreAccess>>(named("audioMuseAccess"))) }
    single { SongPathPlayer.of(get(), get<SourceRepository>()::activeSourceIdOnce, get()) }
    viewModel { params ->
        val sources = get<SourceRepository>()
        val tester = AudioMuseConnectionTester()
        AudioMuseSettingsViewModel(
            params.get<Long>(),
            get(),
            combine(sources.offline, networkAvailable(context.applicationContext)) { offline, connected -> offline || !connected },
            tester::test,
        )
    }
    viewModel {
        val sync = get<SyncManager>()
        val database = context.getDatabasePath("subtracks.db")
        StorageViewModel(
            counts = activeLibraryCounts(get()),
            syncStatus = sync.status,
            requestSync = { sync.requestSync() },
            artworkCache = CoilArtworkCache(context.applicationContext),
            databaseFiles = { listOf(database, File("${database.path}-wal")) },
        )
    }
    viewModel {
        DownloadsViewModel(
            get(),
            get(),
            get(),
            context.getString(R.string.unknown_artist),
            context.getString(R.string.unknown_album),
        )
    }
    viewModel { params -> AddSourceViewModel(get(), get(), get(), params.getOrNull(), context.resources) }
    viewModel { params -> AlbumDetailViewModel(get(), get(), get(), get(), params.get()) }
    viewModel { params -> ArtistDetailViewModel(get(), get(), get(), get(), params.get(), get()) }
    viewModel { params ->
        val sources = get<SourceRepository>()
        PlaylistDetailViewModel(get(), sources, get(), get(), params.get(), get(), owner = sources::username, showMessage = showMessage)
    }
    viewModel { QueueViewModel(get(), get(), get(), get()) }
    single {
        val sources = get<SourceRepository>()
        PlaylistRepository(get(), writerFor = sources::playlistWriter, libraryChanged = get<QueueRepository>()::invalidateLibraryCache)
    }
    single {
        val library = get<LibraryRepository>()
        QuickPlaylistRepository(
            get(),
            get(),
            alsoFavorite = get<UserPreferences>()::quickPlaylistsAlsoFavorite,
            favorite = { songId: String -> library.setStar(StarType.Song, songId, true) },
        )
    }
    viewModel { params ->
        val request = params.get<AddToPlaylistRequest>()
        val sources = get<SourceRepository>()
        AddToPlaylistViewModel(request, get(), owner = { sources.username(request.sourceId) }, showMessage = showMessage)
    }
    viewModel { params -> RenamePlaylistViewModel(params.get<RenamePlaylistRequest>(), get(), showMessage) }
    viewModel { SaveQueueViewModel(get(), get(), showMessage, cleanup = get<CoroutineScope>(named("io"))) }
    viewModel { params -> QuickPlaylistMenuViewModel(params.get<Song>(), get(), showMessage, work = get<CoroutineScope>(named("io"))) }
    viewModel { params ->
        val sourceId = params.get<Long>()
        val sources = get<SourceRepository>()
        QuickPlaylistPickerViewModel(sourceId, get(), get(), owner = { sources.username(sourceId) })
    }
    viewModel { params -> QuickPlaylistsSettingsViewModel(params.get<Long>(), get(), get()) }
    viewModel { params ->
        val downloads = get<DownloadRepository>()
        val playback = get<PlaybackController>()
        DeletePlaylistViewModel(
            params.get<DeletePlaylistRequest>(),
            get(),
            purgeDownloads = { sourceId, playlistId ->
                downloads.deleteAll(sourceId, DownloadList.Playlist, playlistId)
                playback.refreshMediaItems()
            },
            showMessage = showMessage,
        )
    }
    single { LyricsCache(get<SubtracksDatabase>().lyricsCacheDao()) }
    single { LrclibProvider() }
    single {
        val sources = get<SourceRepository>()
        LyricsRepository(get(), server = LyricsProvider { sources.serverLyrics(it) }, lrclib = get<LrclibProvider>())
    }
    viewModel {
        val library = get<LibraryRepository>()
        val connected = networkAvailable(context.applicationContext).distinctUntilChanged()
        val offline = combine(get<SourceRepository>().offline, connected) { mode, online -> mode || !online }
        LyricsViewModel(
            song = playingSong(get<PlaybackController>().state, library::song),
            preferences = get<UserPreferences>().lyrics(),
            offline = offline,
            loader = LyricsLoader.from(get()),
        )
    }
}

/** A widget tap has no screen to show a snackbar on, so its messages are toasts. */
private fun showWidgetToast(
    context: Context,
    res: Int,
) {
    val app = context.applicationContext
    androidx.core.content.ContextCompat.getMainExecutor(app).execute {
        android.widget.Toast
            .makeText(app, res, android.widget.Toast.LENGTH_LONG)
            .show()
    }
}

private fun downloadsRoot(context: Context): File =
    File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir, "downloads")
