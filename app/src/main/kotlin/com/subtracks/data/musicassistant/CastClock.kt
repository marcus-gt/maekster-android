package com.subtracks.data.musicassistant

import kotlin.math.roundToLong

@ConsistentCopyVisibility
data class CastClock private constructor(
    private val positionMs: Long,
    private val sampledAtMs: Long,
    private val playing: Boolean,
    val serverClockOffsetMs: Long?,
) {
    fun positionAt(nowMs: Long): Long = positionMs + if (playing) (nowMs - sampledAtMs).coerceAtLeast(0) else 0

    fun seek(
        seconds: Double,
        nowMs: Long,
    ): CastClock = copy(positionMs = seconds.toPositionMs(), sampledAtMs = nowMs)

    companion object {
        fun fromQueue(
            queue: MaPlayerQueue,
            wallTimeMs: Long,
            nowMs: Long,
        ): CastClock {
            val serverSampleMs = queue.elapsedTimeLastUpdated?.takeIf(Double::isFinite)?.let { (it * 1000).roundToLong() }
            // Estimate the offset at receipt, then advance on the monotonic clock.
            return CastClock(
                positionMs = queue.elapsedTime.toPositionMs(),
                sampledAtMs = nowMs,
                playing = queue.state == MaPlaybackState.Playing,
                serverClockOffsetMs = serverSampleMs?.let { wallTimeMs - it },
            )
        }
    }
}

internal fun Double.toPositionMs(): Long = if (isFinite()) (coerceAtLeast(0.0) * 1000).roundToLong() else 0
