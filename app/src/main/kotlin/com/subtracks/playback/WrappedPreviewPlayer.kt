package com.subtracks.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.subtracks.UserAgent
import okhttp3.OkHttpClient

internal data class WrappedPreview(
    val sourceId: Long,
    val songId: String,
    val durationMs: Long,
)

internal data class WrappedPreviewState(
    val preview: WrappedPreview?,
    val foreground: Boolean,
    val playing: Boolean,
    val muted: Boolean,
    val nextPreview: WrappedPreview? = null,
)

internal class WrappedPreviewPlayer(
    context: Context,
    private val resolve: (WrappedPreview) -> String?,
    private val createPlayer: (String, WrappedPreview) -> Player,
) {
    constructor(
        context: Context,
        http: OkHttpClient,
        resolve: (WrappedPreview) -> String?,
    ) : this(context, resolve, { uri, preview -> buildPreviewPlayer(context, http, uri, preview) })

    private class Voice(
        val player: Player,
        var gain: Float = 0f,
    )

    private data class Preload(
        val preview: WrappedPreview,
        val player: Player?,
    )

    private val handler = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var preview: WrappedPreview? = null
    private var incoming: Voice? = null
    private var outgoing: Voice? = null
    private var nextPreview: WrappedPreview? = null
    private var preloaded: Preload? = null
    private var fade: Runnable? = null
    private var muted = false
    private var abandonFocus: (() -> Unit)? = null
    private var focusGranted = false
    private var focusGeneration = 0L
    private var playing = false
    private var interrupted = false
    private var failed = false

    fun update(state: WrappedPreviewState) {
        playing = state.playing && state.foreground
        muted = state.muted
        if (preview != state.preview) {
            cancelFade()
            incoming?.let { voice ->
                if (voice.gain > 0f && voice.gain >= (outgoing?.gain ?: 0f)) {
                    releaseOutgoing()
                    outgoing = voice
                } else {
                    voice.player.release()
                }
            }
            val prepared = preloaded?.takeIf { it.preview == state.preview }
            incoming = prepared?.player?.let { Voice(it) }
            if (prepared != null) preloaded = null
            preview = state.preview
            failed = false
        }
        nextPreview = state.nextPreview?.takeUnless { it == preview }
        if (preloaded?.preview != nextPreview || !state.foreground) releasePreload()
        if (!state.foreground) {
            cancelFade()
            releaseOutgoing()
            incoming?.player?.pause()
            releaseFocus()
            interrupted = false
            return
        }
        val track = preview
        if (playing && !interrupted && !failed && track != null) {
            if (incoming == null) {
                val uri = resolve(track)
                if (uri == null) {
                    failed = true
                } else if (abandonFocus != null || requestFocus()) {
                    incoming = Voice(newPlayer(uri, track))
                }
            } else if (abandonFocus == null) {
                requestFocus()
            }
        }
        applyPlayback()
    }

    private fun newPlayer(
        uri: String,
        track: WrappedPreview,
    ): Player =
        createPlayer(uri, track).apply {
            volume = 0f
            addListener(previewListener(this))
        }

    private fun prepareNext() {
        val track = nextPreview ?: return
        if (preloaded != null || !playing || interrupted || outgoing != null) return
        if (incoming?.player?.let { it.playbackState != Player.STATE_READY } == true) return
        preloaded = Preload(track, resolve(track)?.let { newPlayer(it, track) })
    }

    private fun releasePreload() {
        val player = preloaded?.player
        preloaded = null
        player?.release()
    }

    private fun previewListener(player: Player) =
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && incoming?.player == player) applyPlayback()
            }

            override fun onPlayerError(error: PlaybackException) {
                preloaded?.takeIf { it.player == player }?.let {
                    preloaded = it.copy(player = null)
                    player.release()
                    return
                }
                if (incoming?.player != player && outgoing?.player != player) return
                cancelFade()
                if (incoming?.player == player) {
                    failed = true
                    incoming = null
                    player.release()
                } else if (outgoing?.player == player) {
                    releaseOutgoing()
                }
                applyPlayback()
            }

            override fun onPlayWhenReadyChanged(
                playWhenReady: Boolean,
                reason: Int,
            ) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY &&
                    (incoming?.player == player || outgoing?.player == player)
                ) {
                    interrupted = true
                    clearPlayers()
                }
            }
        }

    private fun applyPlayback() {
        val active = playing && focusGranted && !interrupted
        updateVolumes()
        incoming?.player?.playWhenReady = active
        outgoing?.player?.playWhenReady = active
        if (!active) {
            cancelFade()
        } else if (fade == null &&
            (incoming == null || incoming?.player?.playbackState == Player.STATE_READY) &&
            (outgoing != null || (incoming?.gain ?: 1f) < 1f)
        ) {
            startFade()
        }
        if (incoming == null && outgoing == null && (preview == null || failed)) releaseFocus()
        prepareNext()
    }

    private fun startFade() {
        val start = SystemClock.uptimeMillis()
        val duration = if (outgoing == null) FADE_IN_DURATION_MS else FADE_DURATION_MS
        val incomingGain = incoming?.gain ?: 0f
        val outgoingGain = outgoing?.gain ?: 0f
        val tick =
            object : Runnable {
                override fun run() {
                    val fraction = ((SystemClock.uptimeMillis() - start) / duration.toFloat()).coerceAtMost(1f)
                    incoming?.gain = incomingGain + (1f - incomingGain) * fraction
                    outgoing?.gain = outgoingGain * (1f - fraction)
                    updateVolumes()
                    if (fraction < 1f) {
                        handler.postDelayed(this, FADE_STEP_MS)
                    } else {
                        fade = null
                        releaseOutgoing()
                        applyPlayback()
                    }
                }
            }
        fade = tick
        handler.postDelayed(tick, FADE_STEP_MS)
    }

    private fun cancelFade() {
        fade?.let(handler::removeCallbacks)
        fade = null
    }

    private fun updateVolumes() {
        val volume = if (muted) 0f else PREVIEW_VOLUME
        incoming?.let { it.player.volume = volume * it.gain }
        outgoing?.let { it.player.volume = volume * it.gain }
    }

    @Suppress("DEPRECATION")
    private fun requestFocus(): Boolean {
        // Transient focus lets the session player pause and recover through its normal Media3 focus handling.
        val generation = ++focusGeneration
        val listener =
            AudioManager.OnAudioFocusChangeListener { change ->
                if (generation != focusGeneration) return@OnAudioFocusChangeListener
                focusGranted = change == AudioManager.AUDIOFOCUS_GAIN
                if (change == AudioManager.AUDIOFOCUS_LOSS) {
                    interrupted = true
                    releaseFocus()
                }
                applyPlayback()
            }
        val request: Pair<Int, () -> Unit> =
            if (Build.VERSION.SDK_INT >= 26) {
                requestModernFocus(listener)
            } else {
                audio.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) to
                    { audio.abandonAudioFocus(listener) }
            }
        val (result, abandon) = request
        focusGranted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (focusGranted) abandonFocus = abandon
        return focusGranted
    }

    @RequiresApi(26)
    private fun requestModernFocus(listener: AudioManager.OnAudioFocusChangeListener): Pair<Int, () -> Unit> {
        val request =
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes
                        .Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                ).setOnAudioFocusChangeListener(listener)
                .setWillPauseWhenDucked(true)
                .build()
        return audio.requestAudioFocus(request) to { audio.abandonAudioFocusRequest(request) }
    }

    private fun releaseFocus() {
        focusGeneration++
        abandonFocus?.invoke()
        abandonFocus = null
        focusGranted = false
    }

    private fun releaseOutgoing() {
        val player = outgoing?.player
        outgoing = null
        player?.release()
    }

    private fun clearPlayers() {
        cancelFade()
        releasePreload()
        releaseOutgoing()
        val player = incoming?.player
        incoming = null
        player?.release()
        releaseFocus()
    }

    fun close() {
        clearPlayers()
        preview = null
        nextPreview = null
    }
}

private const val PREVIEW_VOLUME = 0.9f
private const val FADE_IN_DURATION_MS = 250L
private const val FADE_DURATION_MS = 1_500L
private const val FADE_STEP_MS = 25L

@androidx.annotation.OptIn(UnstableApi::class)
private fun buildPreviewPlayer(
    context: Context,
    http: OkHttpClient,
    uri: String,
    preview: WrappedPreview,
): ExoPlayer {
    val mediaSource =
        DefaultMediaSourceFactory(context).setDataSourceFactory(
            mediaDataSourceFactory(context, null, OkHttpDataSource.Factory(http).setUserAgent(UserAgent.value)),
        )
    return ExoPlayer.Builder(context).setMediaSourceFactory(mediaSource).build().apply {
        setHandleAudioBecomingNoisy(true)
        setMediaItem(MediaItem.fromUri(uri), (preview.durationMs * 0.35).toLong())
        prepare()
    }
}
