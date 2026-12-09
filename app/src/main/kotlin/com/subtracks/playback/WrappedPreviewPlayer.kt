package com.subtracks.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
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
)

@androidx.annotation.OptIn(UnstableApi::class)
internal class WrappedPreviewPlayer(
    private val context: Context,
    private val http: OkHttpClient,
    private val resolve: (WrappedPreview) -> String?,
) {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var preview: WrappedPreview? = null
    private var player: ExoPlayer? = null
    private var abandonFocus: (() -> Unit)? = null
    private var focusGranted = false
    private var focusGeneration = 0L
    private var playing = false
    private var interrupted = false
    private var failed = false

    fun update(state: WrappedPreviewState) {
        playing = state.playing && state.foreground
        if (preview != state.preview) {
            releasePlayer()
            preview = state.preview
            failed = false
            if (preview == null) releaseFocus()
        }
        if (!state.foreground) {
            player?.pause()
            releaseFocus()
            interrupted = false
            return
        }
        val track = preview
        if (playing && !interrupted && !failed && track != null) {
            if (player == null) {
                val uri = resolve(track)
                if (uri == null) {
                    releaseFocus()
                } else if (abandonFocus != null || requestFocus()) {
                    player = createPlayer(uri, track)
                }
            } else if (abandonFocus == null) {
                requestFocus()
            }
        }
        player?.volume = if (state.muted) 0f else 0.9f
        applyPlayback()
    }

    private fun createPlayer(
        uri: String,
        preview: WrappedPreview,
    ): ExoPlayer {
        val mediaSource =
            DefaultMediaSourceFactory(context).setDataSourceFactory(
                mediaDataSourceFactory(context, null, OkHttpDataSource.Factory(http).setUserAgent(UserAgent.value)),
            )
        return ExoPlayer.Builder(context).setMediaSourceFactory(mediaSource).build().apply {
            setHandleAudioBecomingNoisy(true)
            addListener(
                object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        if (player == this@apply) {
                            failed = true
                            clearPlayer()
                        }
                    }

                    override fun onPlayWhenReadyChanged(
                        playWhenReady: Boolean,
                        reason: Int,
                    ) {
                        if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY && player == this@apply) {
                            interrupted = true
                            clearPlayer()
                        }
                    }
                },
            )
            setMediaItem(MediaItem.fromUri(uri), (preview.durationMs * 0.35).toLong())
            prepare()
        }
    }

    private fun applyPlayback() {
        player?.playWhenReady = playing && focusGranted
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

    private fun releasePlayer() {
        player?.release()
        player = null
    }

    private fun clearPlayer() {
        releasePlayer()
        releaseFocus()
    }

    fun close() {
        clearPlayer()
        preview = null
    }
}
