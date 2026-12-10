package com.subtracks.playback

import android.content.Context
import android.os.Looper
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class WrappedPreviewPlayerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val players = mutableListOf<PreviewPlayer>()
    private val audio =
        WrappedPreviewPlayer(context, { it.songId }) { _, _ ->
            PreviewPlayer(ExoPlayer.Builder(context).build()).also(players::add)
        }
    private val first = WrappedPreview(1, "first", 100_000)
    private val second = WrappedPreview(1, "second", 100_000)
    private val third = WrappedPreview(1, "third", 100_000)

    @After
    fun close() = audio.close()

    @Test
    fun `ready preview crossfades with the previous track and same track continues`() {
        val previous = startFirst()
        audio.update(state(first))
        assertEquals(1, players.size)

        audio.update(state(second))
        val next = players.last()
        advance(1_500)
        assertVolume(0.9f, previous)
        assertVolume(0f, next)
        assertFalse(previous.released)

        next.ready()
        advance(750)
        assertVolume(0.45f, previous)
        assertVolume(0.45f, next)
        assertTrue(previous.playWhenReady)
        assertTrue(next.playWhenReady)

        advance(750)
        assertTrue(previous.released)
        assertVolume(0.9f, next)
    }

    @Test
    fun `next preview prepares silently and overlaps as soon as the slide changes`() {
        audio.update(state(first).copy(nextPreview = second))
        val previous = players.first()
        previous.ready()
        advance(250)
        assertVolume(0.9f, previous)
        assertEquals(2, players.size)
        val next = players.last()
        next.ready()
        assertFalse(next.playWhenReady)
        assertVolume(0f, next)

        audio.update(state(second).copy(nextPreview = third))
        assertEquals(2, players.size)
        advance(750)
        assertTrue(previous.playWhenReady)
        assertTrue(next.playWhenReady)
        assertVolume(0.45f, previous)
        assertVolume(0.45f, next)

        advance(750)
        assertTrue(previous.released)
        assertVolume(0.9f, next)
        assertEquals(3, players.size)
        val staged = players.last()
        audio.update(state(second).copy(foreground = false, nextPreview = third))
        assertTrue(staged.released)
        assertFalse(next.playWhenReady)
    }

    @Test
    fun `hold and mute affect both voices and background drops the outgoing voice`() {
        val previous = startFirst()
        audio.update(state(second))
        val next = players.last()
        next.ready()
        advance(750)
        audio.update(state(second).copy(playing = false, muted = true))
        advance(1_500)
        assertFalse(previous.released)
        assertFalse(previous.playWhenReady)
        assertFalse(next.playWhenReady)
        assertVolume(0f, previous)
        assertVolume(0f, next)

        audio.update(state(second))
        assertVolume(0.45f, previous)
        assertVolume(0.45f, next)
        audio.update(state(second).copy(foreground = false))
        assertTrue(previous.released)
        assertFalse(next.playWhenReady)
    }

    @Test
    fun `rapid navigation drops the unready voice and a silent slide fades out`() {
        val previous = startFirst()
        audio.update(state(second))
        val skipped = players.last()
        audio.update(state(third))
        assertTrue(skipped.released)
        assertFalse(previous.released)
        assertVolume(0.9f, previous)

        audio.update(state(null))
        advance(1_500)
        assertTrue(previous.released)
        assertTrue(players.last().released)
    }

    private fun startFirst(): PreviewPlayer {
        audio.update(state(first))
        return players.single().also {
            it.ready()
            advance(1_500)
            assertVolume(0.9f, it)
        }
    }

    private fun state(preview: WrappedPreview?) = WrappedPreviewState(preview, foreground = true, playing = true, muted = false)

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun assertVolume(
        expected: Float,
        player: Player,
    ) = assertEquals(expected, player.volume, 0.001f)

    private class PreviewPlayer(
        private val delegate: Player,
    ) : ForwardingPlayer(delegate) {
        private lateinit var listener: Player.Listener
        private var state = Player.STATE_BUFFERING
        private var currentVolume = 1f
        private var playing = false
        var released = false
            private set

        override fun addListener(listener: Player.Listener) {
            this.listener = listener
        }

        override fun getPlaybackState() = state

        override fun setVolume(volume: Float) {
            currentVolume = volume
        }

        override fun getVolume() = currentVolume

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            playing = playWhenReady
        }

        override fun getPlayWhenReady() = playing

        override fun pause() {
            playing = false
        }

        override fun release() {
            delegate.release()
            released = true
        }

        fun ready() {
            state = Player.STATE_READY
            listener.onPlaybackStateChanged(state)
        }
    }
}
