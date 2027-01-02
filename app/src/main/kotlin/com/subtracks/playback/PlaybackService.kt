package com.subtracks.playback

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import coil3.SingletonImageLoader
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.subtracks.MainActivity
import com.subtracks.R
import com.subtracks.UserAgent
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.musicassistant.CastSession
import com.subtracks.data.musicassistant.MusicAssistantException
import com.subtracks.data.net.ServerHeaders
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.repo.LibraryRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.source.StarType
import com.subtracks.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.koin.core.context.GlobalContext
import java.io.File

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private var localPlayer: Player? = null
    private var remotePlayer: MusicAssistantPlayer? = null
    private var targetJob: Job? = null
    private var taskRemovalJob: Job? = null
    private var castStarJob: Job? = null
    private var starSourceId: Long? = null
    private var artworkLoader: CoverArtBitmapLoader? = null
    private var historyTracker: PlaybackOccurrenceTracker? = null
    private var historySampling: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var sourceRepository: SourceRepository? = null
    private var library: LibraryRepository? = null
    private var currentSongId: String? = null
    private var starred = false
    private var starJob: Job? = null

    private val gainProcessor: ReplayGainProcessor = ReplayGainProcessor { replayGain.applyItem(it) }
    private val replayGain: ReplayGainController = ReplayGainController { gainProcessor.setLinearGain(it) }

    private var homeChangesJob: Job? = null

    private fun libraryCallback(router: AutoPlayRouter): MediaLibrarySession.Callback {
        return object : AutoLibraryCallback(this, scope, router) {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ): MediaSession.ConnectionResult {
                val base = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller).build()
                val result =
                    MediaSession.ConnectionResult
                        .AcceptedResultBuilder(session, controller)
                        .setAvailableSessionCommands(
                            base.availableSessionCommands
                                .buildUpon()
                                .add(STAR_COMMAND)
                                .add(MIX_COMMAND)
                                .build(),
                        )
                return result.build()
            }

            override fun onPostConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ) {
                if (isCar(session, controller)) publishButtons()
            }

            override fun onDisconnected(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ) {
                if (isCar(session, controller)) publishButtons(leaving = controller)
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle,
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    STAR_COMMAND.customAction -> {
                        toggleStar()
                    }

                    MIX_COMMAND.customAction -> {
                        scope.launch {
                            try {
                                router.mixFromPlaying()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                session.sendError(controller, driverError(this@PlaybackService, error))
                            }
                        }
                    }

                    else -> {
                        return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }
    }

    @OptIn(UnstableApi::class, ExperimentalApi::class)
    override fun onCreate() {
        super.onCreate()
        val sources = GlobalContext.get().get<SourceRepository>()
        sourceRepository = sources
        library = GlobalContext.get().get<LibraryRepository>()
        val preferences = GlobalContext.get().get<UserPreferences>()
        val cache = StreamCache.open(this)
        scope.launch {
            preferences
                .replayGainMode()
                .combine(preferences.replayGainPreampDb()) { mode, preamp -> ReplayGainSettings(mode, preamp) }
                .collect(replayGain::setSettings)
        }
        val attributes =
            AudioAttributes
                .Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setUsage(C.USAGE_MEDIA)
                .build()
        val exoPlayer =
            ExoPlayer
                .Builder(this)
                .setRenderersFactory(ReplayGainRenderersFactory(this, gainProcessor))
                .setAudioAttributes(attributes, true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(this)
                        .setEnableClippingInMediaPeriod(true)
                        .setDataSourceFactory(
                            mediaDataSourceFactory(
                                this,
                                cache,
                                OkHttpDataSource.Factory(streamingClient()).setUserAgent(UserAgent.value),
                            ),
                        ),
                ).build()
        val player = KnownDurationPlayer(exoPlayer)
        localPlayer = player
        phonePlayer = player
        val koin = GlobalContext.get()
        val history = PlaybackHistoryRecorder(koin.get<SubtracksDatabase>().playEventDao(), koin.get()).tracker
        historyTracker = history
        player.addListener(history)
        player.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(
                    mediaItem: MediaItem?,
                    reason: Int,
                ) {
                    if (remotePlayer == null) observeStar(mediaItem?.mediaId)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    historySampling?.cancel()
                    historySampling =
                        if (isPlaying) {
                            scope.launch {
                                while (isActive) {
                                    delay(1_000)
                                    history.sample(player)
                                }
                            }
                        } else {
                            null
                        }
                }
            },
        )
        val loader =
            CoverArtBitmapLoader(
                applicationContext,
                sources,
                SingletonImageLoader.get(this),
            )
        artworkLoader = loader
        val router =
            AutoPlayRouter(
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
                sortNameMode = koin.get<UserPreferences>().sortNameMode(),
            )
        session =
            MediaLibrarySession
                .Builder(this, player, libraryCallback(router))
                .setSessionActivity(
                    PendingIntent.getActivity(
                        this,
                        0,
                        Intent(this, MainActivity::class.java)
                            .setAction(MainActivity.ACTION_OPEN_NOW_PLAYING),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ).setBitmapLoader(loader)
                .build()
                .also(::addSession)
        // Tell a connected car to reload Home, debounced so the grid doesn't reorder under the driver's finger.
        homeChangesJob =
            scope.launch {
                launch { notifyHomeChanges(router) }
                notifyLibraryChanges(router)
            }

        val target = koin.get<PlaybackController>().target
        val cast = koin.get<CastSession>()
        targetJob =
            scope.launch {
                target.collect { selected ->
                    when (selected) {
                        PlaybackTarget.Phone -> {
                            val remote = remotePlayer ?: return@collect
                            session?.setPlayer(player)
                            remote.release()
                            remotePlayer = null
                            exoPlayer.setAudioAttributes(attributes, true)
                            observeStar(player.currentMediaItem?.mediaId)
                        }

                        is PlaybackTarget.Speaker -> {
                            if (remotePlayer != null) return@collect
                            exoPlayer.pause()
                            exoPlayer.setAudioAttributes(attributes, false)
                            val remote =
                                MusicAssistantPlayer(
                                    player.applicationLooper,
                                    scope,
                                    cast,
                                    target,
                                    getString(R.string.music_assistant_title),
                                )
                            remotePlayer = remote
                            session?.setPlayer(remote)
                            observeStar(null)
                        }
                    }
                }
            }
        castStarJob =
            scope.launch {
                combine(target, cast.playerSnapshot, cast.queue, cast.currentItem) { selected, players, queue, item ->
                    val activeQueue = players.castingQueue((selected as? PlaybackTarget.Speaker)?.playerId, queue)
                    item?.takeIf { activeQueue?.currentItem?.queueItemId == it.queueItemId }?.let { it.sourceId to it.songId }
                }.distinctUntilChanged().collect { item ->
                    if (remotePlayer != null) observeStar(item?.second, item?.first)
                }
            }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    @kotlin.OptIn(FlowPreview::class)
    private suspend fun notifyHomeChanges(router: AutoPlayRouter) {
        router
            .homeChanges()
            .drop(1)
            .debounce(HOME_CHANGE_DEBOUNCE_MS)
            .collect { session?.notifyChildrenChanged(AutoPlayRouter.HOME, 0, null) }
    }

    @kotlin.OptIn(FlowPreview::class)
    private suspend fun notifyLibraryChanges(router: AutoPlayRouter) {
        router
            .libraryChanges()
            .drop(1)
            .debounce(HOME_CHANGE_DEBOUNCE_MS)
            .collect {
                val session = session ?: return@collect
                for (node in listOf(
                    AutoPlayRouter.LIBRARY,
                    AutoPlayRouter.LIB_PLAYLISTS,
                    AutoPlayRouter.LIB_ALBUMS,
                    AutoPlayRouter.LIB_ARTISTS,
                )) {
                    session.notifyChildrenChanged(node, 0, null)
                }
            }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (session == null || taskRemovalJob?.isActive == true) return
        taskRemovalJob =
            scope.launch {
                val koin = GlobalContext.get()
                val stopMusic = koin.get<UserPreferences>().stopMusicOnSwipeAway().first()
                val playback = koin.get<PlaybackController>()
                val cast = koin.get<CastSession>()
                val speaker = playback.target.value as? PlaybackTarget.Speaker
                val phone = localPlayer
                if (speaker == null && !stopMusic && phone?.playWhenReady == true &&
                    (phone.playbackState == Player.STATE_READY || phone.playbackState == Player.STATE_BUFFERING)
                ) {
                    return@launch
                }

                try {
                    if (speaker == null) {
                        phone?.pause()
                        playback.savePositionOnTaskRemoval()
                    } else if (stopMusic) {
                        withTimeoutOrNull(CAST_SWIPE_PAUSE_TIMEOUT_MS) {
                            try {
                                cast.commandQueue(speaker.playerId) { queueId, _ -> pause(queueId) }
                            } catch (_: MusicAssistantException) {
                                Log.w("playback", "could not pause speaker on task removal")
                            }
                        }
                    }
                } finally {
                    cast.suspendUntilForeground()
                    // The app's controller still binds the service. Releasing the session disconnects it.
                    stopSelf()
                    releaseSession()
                }
            }
    }

    private fun observeStar(
        songId: String?,
        castSourceId: Long? = null,
    ) {
        starJob?.cancel()
        currentSongId = null
        starSourceId = castSourceId
        starred = false
        publishButtons()
        val library = library ?: return
        if (songId == null) return
        if (castSourceId == null) {
            currentSongId = songId
            publishButtons()
        }
        starJob =
            scope.launch {
                val sourceId = castSourceId ?: sourceRepository?.activeSourceIdOnce() ?: return@launch
                library.song(sourceId, songId).collect { song ->
                    currentSongId = songId.takeIf { castSourceId == null || song != null }
                    starred = song?.starred != null
                    publishButtons()
                }
            }
    }

    /**
     * The heart while a library song plays, plus Instant Mix while a car is connected (AA-05). Android Auto reads the
     * platform session's custom actions, which Media3 builds from the session-wide list (the same one the notification
     * uses), so per-controller buttons never reach it. Outside the car the phone keeps the heart alone.
     */
    private fun publishButtons(leaving: MediaSession.ControllerInfo? = null) {
        val session = session ?: return
        val car = session.connectedControllers.any { it != leaving && isCar(session, it) }
        session.setMediaButtonPreferences(buttons(car))
    }

    private fun buttons(car: Boolean): List<CommandButton> {
        if (currentSongId == null) return emptyList()
        val heart = starButton(starred)
        return if (car) listOf(heart, instantMixButton(getString(R.string.instant_mix_title))) else listOf(heart)
    }

    private fun isCar(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): Boolean =
        carControllerForTest?.invoke(controller)
            ?: (session.isAutoCompanionController(controller) || session.isAutomotiveController(controller))

    private fun toggleStar() {
        val songId = currentSongId ?: return
        library?.toggleStar(StarType.Song, songId, expectedSourceId = starSourceId)
    }

    private fun starButton(isStarred: Boolean): CommandButton =
        favoriteButton(isStarred, getString(if (isStarred) R.string.actions_unstar else R.string.actions_star))

    private fun streamingClient(): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor(Log.interceptor())
            // The server's custom headers, checked per hop so a redirect to another host gets none.
            .addNetworkInterceptor(GlobalContext.get().get<ServerHeaders>().interceptor())
            .addInterceptor { chain ->
                val started = SystemClock.elapsedRealtime()
                val response = chain.proceed(chain.request())
                Log.d(
                    "stream",
                    "range=${chain.request().header("Range")} code=${response.code} " +
                        "contentRange=${response.header("Content-Range")} " +
                        "length=${response.body.contentLength()} in ${SystemClock.elapsedRealtime() - started}ms",
                )
                response
            }.build()

    private fun releaseSession() {
        targetJob?.cancel()
        castStarJob?.cancel()
        homeChangesJob?.cancel()
        starJob?.cancel()
        historySampling?.cancel()
        if (phonePlayer === localPlayer) phonePlayer = null
        session?.release()
        session = null
        remotePlayer?.release()
        remotePlayer = null
        localPlayer?.let { player ->
            historyTracker?.let {
                it.sample(player)
                it.finish()
                player.removeListener(it)
            }
            player.release()
        }
        localPlayer = null
        historyTracker = null
    }

    companion object {
        private const val CAST_SWIPE_PAUSE_TIMEOUT_MS = 1_000L

        /** At least 5 s (spec §4), so a play that bumps Recently played doesn't reshuffle Home at once. */
        private const val HOME_CHANGE_DEBOUNCE_MS = 5_000L

        internal var phonePlayer: Player? = null
            private set

        /** Lets a Robolectric test treat its own browser as a car; Android Auto can't connect there. */
        @VisibleForTesting
        internal var carControllerForTest: ((MediaSession.ControllerInfo) -> Boolean)? = null
    }

    override fun onDestroy() {
        releaseSession()
        scope.cancel()
        artworkLoader?.shutdown()
        artworkLoader = null
        super.onDestroy()
    }
}

// The command keeps its old name so controllers that already know it keep working.
internal val STAR_COMMAND = SessionCommand("com.subtracks.STAR", Bundle.EMPTY)

/** Android Auto's Now Playing button for an Instant Mix of the playing song (AA-05). */
internal val MIX_COMMAND = SessionCommand("maekster.INSTANT_MIX", Bundle.EMPTY)

@OptIn(UnstableApi::class)
internal fun instantMixButton(displayName: String): CommandButton =
    CommandButton
        .Builder(CommandButton.ICON_RADIO)
        .setSessionCommand(MIX_COMMAND)
        .setDisplayName(displayName)
        .build()

/** The notification's favorite button: a filled heart once the track is a favorite, an outline before. */
internal fun favoriteButton(
    isFavorite: Boolean,
    displayName: String,
): CommandButton =
    CommandButton
        .Builder(if (isFavorite) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
        .setSessionCommand(STAR_COMMAND)
        .setDisplayName(displayName)
        .build()

// Process-scoped so it is never released while a loader thread is still committing to it, and so
// a recreated service does not try to lock the directory a second time.
@OptIn(UnstableApi::class)
private object StreamCache {
    @Volatile
    private var instance: SimpleCache? = null

    fun open(context: Context): SimpleCache? =
        instance ?: synchronized(this) {
            instance ?: runCatching {
                SimpleCache(
                    File(context.cacheDir, STREAM_CACHE_DIR),
                    LeastRecentlyUsedCacheEvictor(STREAM_CACHE_BYTES),
                    StandaloneDatabaseProvider(context),
                )
            }.onFailure { Log.w("playback", "stream cache unavailable: ${it.message}") }
                .getOrNull()
                ?.also { instance = it }
        }

    private const val STREAM_CACHE_DIR = "stream-cache"
    private const val STREAM_CACHE_BYTES = 64L * 1024 * 1024
}

@OptIn(UnstableApi::class)
internal fun mediaDataSourceFactory(
    context: Context,
    cache: Cache?,
    upstream: DataSource.Factory,
): DataSource.Factory {
    val known = KnownLengthDataSourceFactory(upstream)
    val source: DataSource.Factory =
        if (cache == null) {
            known
        } else {
            CacheDataSource
                .Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(known)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        }
    return DefaultDataSource.Factory(context, source)
}
