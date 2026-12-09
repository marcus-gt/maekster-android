package com.subtracks.data.wrapped

import com.subtracks.data.db.PlayEventDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import java.time.ZoneId

class DeviceWrappedHistory(
    private val playEventDao: PlayEventDao,
) {
    fun plays(
        sourceId: Long,
        period: WrappedPeriod,
        today: LocalDate,
        zone: ZoneId,
    ): Flow<List<WrappedPlay>> {
        val bounds = period.bounds(today, zone)
        return playEventDao.wrappedPlays(sourceId, bounds.from, bounds.until).distinctUntilChanged()
    }

    internal fun oldestPlayAt(
        sourceId: Long,
        now: Long,
    ): Flow<Long?> = playEventDao.oldestWrappedPlayAt(sourceId, now).distinctUntilChanged()

    fun recap(
        sourceId: Long,
        period: WrappedPeriod,
        today: LocalDate,
        zone: ZoneId,
    ): Flow<WrappedRecap> =
        plays(sourceId, period, today, zone)
            .map { aggregateWrapped(it, period, today, zone) }
            .flowOn(Dispatchers.Default)
}
