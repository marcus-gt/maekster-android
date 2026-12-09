package com.subtracks.data.wrapped

import com.subtracks.data.listenbrainz.HistoryListen
import com.subtracks.data.listenbrainz.ListenBrainzHistoryAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

enum class WrappedHistorySource {
    LISTENBRAINZ,
    LISTENBRAINZ_CACHE,
    DEVICE,
}

data class WrappedHistoryResult(
    val plays: List<WrappedPlay>,
    val source: WrappedHistorySource,
    val fellBackToDevice: Boolean = false,
)

class WrappedHistory internal constructor(
    private val account: suspend () -> ListenBrainzHistoryAccount?,
    private val history: ListenBrainzHistoryStore,
    private val match: suspend (Long, List<HistoryListen>) -> List<WrappedPlay>,
    private val device: DeviceWrappedHistory,
    private val canFetch: suspend () -> Boolean,
) {
    internal fun firstYear(
        sourceId: Long,
        now: Instant,
        zone: ZoneId,
        refresh: Boolean,
    ): Flow<Int> {
        val remote =
            flow {
                val configured = account()
                emit(configured?.let { history.oldestListenAt(it, canFetch(), refresh) })
            }.onStart { emit(null) }
        return device.oldestPlayAt(sourceId, now.epochSecond).combine(remote) { local, oldestListen ->
            val oldest = oldestListen?.takeIf { it in 0..now.epochSecond } ?: local ?: now.epochSecond
            Instant.ofEpochSecond(oldest).atZone(zone).year
        }
    }

    fun plays(
        sourceId: Long,
        period: WrappedPeriod,
        now: Instant,
        zone: ZoneId,
        refresh: Boolean = false,
    ): Flow<WrappedHistoryResult> =
        flow {
            val configured = account()
            val today = now.atZone(zone).toLocalDate()
            val bounds = period.bounds(today, zone)
            val todayStart = today.atStartOfDay(zone).toEpochSecond()
            val allTimeKey = "all|${zone.id}"
            val key = if (period == WrappedPeriod.AllTime) allTimeKey else bounds.cacheKey()
            val enclosingYear =
                (period as? WrappedPeriod.Month)?.let {
                    WrappedPeriod.Year(it.value.year).bounds(today, zone).cacheKey()
                }
            val coveredUntil = minOf(bounds.until, now.epochSecond + 1)
            val snapshot =
                configured?.takeIf { bounds.from < coveredUntil }?.let {
                    history.load(
                        account = it,
                        bounds = bounds.copy(until = coveredUntil),
                        cachePeriod = key,
                        finalized = bounds.until < todayStart - 2 * 86_400,
                        refresh = refresh,
                        canFetch = canFetch(),
                        enclosingYear = enclosingYear,
                        allTimeFallback = allTimeKey.takeUnless { period == WrappedPeriod.AllTime },
                        monthFallbacks =
                            if (period is WrappedPeriod.Month) {
                                emptySequence()
                            } else {
                                cachedMonthBounds(
                                    bounds,
                                    coveredUntil,
                                    today,
                                    zone,
                                )
                            },
                    )
                }
            if (snapshot != null) {
                val source = if (snapshot.cached) WrappedHistorySource.LISTENBRAINZ_CACHE else WrappedHistorySource.LISTENBRAINZ
                emit(WrappedHistoryResult(match(sourceId, snapshot.listens), source))
            } else {
                emitAll(
                    device.plays(sourceId, period, today, zone).map {
                        WrappedHistoryResult(it, WrappedHistorySource.DEVICE, fellBackToDevice = configured != null)
                    },
                )
            }
        }.flowOn(Dispatchers.Default)
}

internal fun WrappedBounds.cacheKey() = "$from|$until"

private fun cachedMonthBounds(
    bounds: WrappedBounds,
    coveredUntil: Long,
    today: LocalDate,
    zone: ZoneId,
): Sequence<WrappedBounds> =
    sequence {
        if (coveredUntil <= bounds.from) return@sequence
        var month = YearMonth.from(Instant.ofEpochSecond(coveredUntil - 1).atZone(zone))
        while (true) {
            val monthBounds = WrappedPeriod.Month(month).bounds(today, zone)
            if (monthBounds.until <= bounds.from) break
            yield(monthBounds)
            month = month.minusMonths(1)
        }
    }
