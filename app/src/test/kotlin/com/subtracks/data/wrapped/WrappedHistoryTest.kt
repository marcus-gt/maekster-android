package com.subtracks.data.wrapped

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.data.db.PlayEventDao
import com.subtracks.data.listenbrainz.HistoryListen
import com.subtracks.data.listenbrainz.ListenBrainzException
import com.subtracks.data.listenbrainz.ListenBrainzHistoryAccount
import com.subtracks.data.listenbrainz.ListenBrainzHistoryApi
import com.subtracks.data.listenbrainz.ListenTrack
import com.subtracks.data.model.PlayEvent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.IOException
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
class WrappedHistoryTest {
    @get:Rule
    val directory = TemporaryFolder()

    private val today = LocalDate.of(2026, 12, 4)
    private val period = WrappedPeriod.Month(YearMonth.from(today))
    private val zone = ZoneOffset.UTC
    private val bounds = period.bounds(today, zone)
    private val activeCursor = today.atHour(12).epochSecond + 1
    private val account = ListenBrainzHistoryAccount("https://listenbrainz.example", "listener")
    private val devicePlay = play(bounds.from, "device")
    private val device =
        DeviceWrappedHistory(
            object : PlayEventDao {
                override suspend fun insert(event: PlayEvent) = error("Unexpected device write")

                override suspend fun firstGenre(
                    sourceId: Long,
                    songId: String,
                ): String = error("Unexpected device read")

                override suspend fun between(
                    sourceId: Long,
                    from: Long,
                    to: Long,
                ): List<PlayEvent> = error("Unexpected device read")

                override fun wrappedPlays(
                    sourceId: Long,
                    from: Long,
                    to: Long,
                ) = flowOf(listOf(devicePlay))

                override fun oldestWrappedPlayAt(
                    sourceId: Long,
                    now: Long,
                ) = flowOf(devicePlay.playedAt)

                override suspend fun count(sourceId: Long): Long = error("Unexpected device read")
            },
        )

    @Test
    fun configuredAccountPrefersRemoteAndPagesWithinPeriod() =
        runBlocking {
            val cursors = mutableListOf<Long>()
            val history =
                history(account) { requested, before ->
                    assertEquals(account, requested)
                    cursors += before
                    when (before) {
                        activeCursor -> listOf(listen(before - 1, "newer"))
                        else -> listOf(listen(bounds.from, "edge"), listen(bounds.from - 1, "outside"))
                    }
                }
            val result = history.plays(7, period, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ, result.source)
            assertEquals(listOf("newer", "edge"), result.plays.map { it.trackId })
            assertEquals(listOf(activeCursor, activeCursor - 1), cursors)
        }

    @Test
    fun currentPeriodExcludesFutureListensOnlineAndOffline() =
        runBlocking {
            val now = today.atHour(12)
            val current = listen(now.epochSecond, "current")
            val future = listen(now.epochSecond + 1, "future")
            val cursors = mutableListOf<Long>()
            val online =
                history(account) { _, before ->
                    cursors += before
                    listOf(future, current).filter { it.listenedAt < before }
                }
            val live = online.plays(7, period, now, zone).first()
            assertEquals(listOf("current"), live.plays.map { it.trackId })
            assertEquals(now.epochSecond + 1, cursors.first())

            val later = online.plays(7, period, now.plusSeconds(1), zone).first()
            assertEquals(listOf("future", "current"), later.plays.map { it.trackId })

            val offline = history(account, canFetch = false) { _, _ -> error("Unexpected network request") }
            val cached = offline.plays(7, period, now, zone).first()
            assertEquals(live.copy(source = WrappedHistorySource.LISTENBRAINZ_CACHE), cached)
        }

    @Test
    fun offlineReadsPersistedHistoryAndIsolatesAccountsAndRoots() =
        runBlocking {
            val online =
                history(account) { _, before ->
                    if (before == activeCursor) listOf(listen(bounds.from, "remote")) else emptyList()
                }
            assertEquals(WrappedHistorySource.LISTENBRAINZ, online.plays(7, period, today.atHour(12), zone).first().source)

            val offline = history(account) { _, _ -> offline() }
            val cached = offline.plays(7, period, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, cached.source)
            assertEquals(listOf("remote"), cached.plays.map { it.trackId })
            assertFalse(cached.fellBackToDevice)

            for (other in listOf(account.copy(username = "other"), account.copy(root = "https://other.example"))) {
                val cold = history(other) { _, _ -> offline() }.plays(7, period, today.atHour(12), zone).first()
                assertEquals(WrappedHistorySource.DEVICE, cold.source)
                assertEquals(listOf(devicePlay), cold.plays)
                assertTrue(cold.fellBackToDevice)
            }
        }

    @Test
    fun offlineModeSkipsNetworkAndUsesCacheOrDeviceEvenOnRefresh() =
        runBlocking {
            val cacheOnly = history(account, canFetch = false) { _, _ -> error("Unexpected network request") }
            val cold = cacheOnly.plays(7, period, today.atHour(12), zone, refresh = true).first()
            assertEquals(WrappedHistoryResult(listOf(devicePlay), WrappedHistorySource.DEVICE, fellBackToDevice = true), cold)

            val online =
                history(account) { _, before ->
                    if (before == activeCursor) listOf(listen(bounds.from, "remote")) else emptyList()
                }
            val live = online.plays(7, period, today.atHour(12), zone).first()
            val warm = cacheOnly.plays(7, period, today.atHour(12), zone, refresh = true).first()
            assertEquals(live.copy(source = WrappedHistorySource.LISTENBRAINZ_CACHE), warm)
        }

    @Test
    fun activePeriodFetchesOnlyUpToTheNewestCachedListenUnlessRefreshed() =
        runBlocking {
            val older = listen(bounds.from, "older")
            val newest = listen(bounds.from + 100, "newest cached")
            val newListen = listen(bounds.from + 200, "new listen")
            val imported = listen(bounds.from + 50, "late import")
            val original =
                history(account) { _, before ->
                    if (before == activeCursor) listOf(newest, older) else emptyList()
                }
            original.plays(7, period, today.atHour(12), zone).first()

            val cursors = mutableListOf<Long>()
            val updated =
                history(account) { _, before ->
                    cursors += before
                    when (before) {
                        activeCursor -> listOf(newListen, newest)
                        newest.listenedAt -> listOf(imported, older)
                        else -> error("Unexpected history cursor")
                    }
                }

            val current = updated.plays(7, period, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ, current.source)
            assertEquals(listOf("new listen", "newest cached", "older"), current.plays.map { it.trackId })
            assertEquals(listOf(activeCursor), cursors)

            val cached = history(account) { _, _ -> offline() }.plays(7, period, today.atHour(12), zone).first()
            assertEquals(current.copy(source = WrappedHistorySource.LISTENBRAINZ_CACHE), cached)

            cursors.clear()
            val refreshed = updated.plays(7, period, today.atHour(12), zone, refresh = true).first()
            assertEquals(listOf("new listen", "newest cached", "late import", "older"), refreshed.plays.map { it.trackId })
            assertEquals(listOf(activeCursor, newest.listenedAt), cursors)
        }

    @Test
    fun aFailedRefreshDoesNotReplaceTheSnapshotWithAPartialPage() =
        runBlocking {
            val online =
                history(account) { _, before ->
                    if (before == activeCursor) listOf(listen(bounds.from, "cached")) else emptyList()
                }
            assertEquals(WrappedHistorySource.LISTENBRAINZ, online.plays(7, period, today.atHour(12), zone).first().source)

            val partial =
                history(account) { _, before ->
                    if (before == activeCursor) listOf(listen(bounds.from + 1, "partial")) else offline()
                }
            val result = partial.plays(7, period, today.atHour(12), zone, refresh = true).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, result.source)
            assertEquals(listOf("cached"), result.plays.map { it.trackId })

            val offline = history(account) { _, _ -> offline() }.plays(7, period, today.atHour(12), zone).first()
            assertEquals(result, offline)
        }

    @Test
    fun snapshotFetchedBeforePeriodClosedRemainsRefreshable() =
        runBlocking {
            val original =
                history(account) { _, before ->
                    if (before == activeCursor) listOf(listen(bounds.from, "original")) else emptyList()
                }
            assertEquals(WrappedHistorySource.LISTENBRAINZ, original.plays(7, period, today.atHour(12), zone).first().source)

            val afterGrace = today.plusMonths(1)
            val offline = history(account) { _, _ -> offline() }.plays(7, period, afterGrace.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, offline.source)
            assertEquals(listOf("original"), offline.plays.map { it.trackId })

            val updated =
                history(account) { _, before ->
                    if (before == bounds.until) listOf(listen(bounds.until - 1, "late")) else emptyList()
                }
            val fresh = updated.plays(7, period, afterGrace.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ, fresh.source)
            assertEquals(listOf("late"), fresh.plays.map { it.trackId })

            val finalized = history(account) { _, _ -> error("Unexpected finalized history refresh") }
            assertEquals(
                fresh.copy(source = WrappedHistorySource.LISTENBRAINZ_CACHE),
                finalized.plays(7, period, afterGrace.atHour(12), zone).first(),
            )
        }

    @Test
    fun cachedYearServesAnUncachedMonthOffline() =
        runBlocking {
            val year = WrappedPeriod.Year(today.year)
            val online =
                history(account) { _, before ->
                    if (before == activeCursor) {
                        listOf(listen(bounds.from, "in month"), listen(bounds.from - 1, "before month"))
                    } else {
                        emptyList()
                    }
                }
            assertEquals(WrappedHistorySource.LISTENBRAINZ, online.plays(7, year, today.atHour(12), zone).first().source)

            val offline = history(account) { _, _ -> offline() }
            val result = offline.plays(7, period, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, result.source)
            assertEquals(listOf("in month"), result.plays.map { it.trackId })
        }

    @Test
    fun fresherYearSnapshotSupersedesStaleMonthOffline() =
        runBlocking {
            val year = WrappedPeriod.Year(today.year)
            val online =
                history(account) { _, before ->
                    if (before == activeCursor) listOf(listen(bounds.from, "early")) else emptyList()
                }
            online.plays(7, period, today.atHour(12), zone).first()

            val later = today.plusDays(7)
            val refreshed =
                history(account) { _, before ->
                    if (before == later.atHour(12).epochSecond + 1) {
                        listOf(listen(bounds.from + 7 * 86_400, "later"), listen(bounds.from, "early"))
                    } else {
                        emptyList()
                    }
                }
            refreshed.plays(7, year, later.atHour(12), zone).first()

            val result = history(account) { _, _ -> offline() }.plays(7, period, later.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, result.source)
            assertEquals(listOf("later", "early"), result.plays.map { it.trackId })
        }

    @Test
    fun finalizedYearServesClosedMonthWithoutFetchingUnlessRefreshed() =
        runBlocking {
            val closedMonth = WrappedPeriod.Month(YearMonth.of(2025, 12))
            val closedYear = WrappedPeriod.Year(2025)
            val monthBounds = closedMonth.bounds(today, zone)
            val cachedListen = listen(monthBounds.from, "cached")
            val original =
                history(account) { _, before ->
                    if (before == closedYear.bounds(today, zone).until) {
                        listOf(cachedListen, listen(monthBounds.from - 1, "earlier"))
                    } else {
                        emptyList()
                    }
                }
            assertEquals(WrappedHistorySource.LISTENBRAINZ, original.plays(7, closedYear, today.atHour(12), zone).first().source)

            var requests = 0
            val refreshable =
                history(account) { _, before ->
                    requests++
                    if (before == monthBounds.until) listOf(listen(monthBounds.from, "updated")) else emptyList()
                }
            val cached = refreshable.plays(7, closedMonth, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, cached.source)
            assertEquals(listOf("cached"), cached.plays.map { it.trackId })
            assertEquals(0, requests)

            val refreshed = refreshable.plays(7, closedMonth, today.atHour(12), zone, refresh = true).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ, refreshed.source)
            assertEquals(listOf("updated"), refreshed.plays.map { it.trackId })
        }

    @Test
    fun cachedAllTimeServesUncachedYearAndMonthOffline() =
        runBlocking {
            val all = WrappedPeriod.AllTime
            val year = WrappedPeriod.Year(today.year)
            val yearBounds = year.bounds(today, zone)
            val online =
                history(account) { _, before ->
                    if (before == activeCursor) {
                        listOf(
                            listen(bounds.from, "in month"),
                            listen(bounds.from - 1, "earlier this year"),
                            listen(yearBounds.from - 1, "previous year"),
                        )
                    } else {
                        emptyList()
                    }
                }
            assertEquals(WrappedHistorySource.LISTENBRAINZ, online.plays(7, all, today.atHour(12), zone).first().source)

            val offline = history(account) { _, _ -> offline() }
            val cachedYear = offline.plays(7, year, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, cachedYear.source)
            assertEquals(listOf("in month", "earlier this year"), cachedYear.plays.map { it.trackId })
            val cachedMonth = offline.plays(7, period, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, cachedMonth.source)
            assertEquals(listOf("in month"), cachedMonth.plays.map { it.trackId })
        }

    @Test
    fun newerCachedMonthExtendsStaleBroadSnapshotsOffline() =
        runBlocking {
            val broadPeriods = listOf(WrappedPeriod.Year(today.year), WrappedPeriod.AllTime)
            val earlier = period.value.atDay(1).minusDays(1)
            val oldListen = listen(earlier.atHour(11).epochSecond, "November")
            val newListen = listen(bounds.from, "December")
            val original =
                history(account) { _, before ->
                    if (before > oldListen.listenedAt) listOf(oldListen) else emptyList()
                }
            for (broad in broadPeriods) {
                original.plays(7, broad, earlier.atHour(12), zone).first()
            }
            val monthly =
                history(account) { _, before ->
                    if (before == activeCursor) listOf(newListen, oldListen) else emptyList()
                }
            monthly.plays(7, period, today.atHour(12), zone).first()

            val offline = history(account, canFetch = false) { _, _ -> error("Unexpected network request") }
            for (broad in broadPeriods) {
                val result = offline.plays(7, broad, today.atHour(12), zone).first()
                assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, result.source)
                assertEquals(listOf("December", "November"), result.plays.map { it.trackId })
            }
        }

    @Test
    fun newerCachedMonthExtendsBroadSnapshotsFetchedOnTheSameDay() =
        runBlocking {
            val broadPeriods = listOf(WrappedPeriod.Year(today.year), WrappedPeriod.AllTime)
            val morning = today.atHour(8)
            val afternoon = today.atHour(14)
            val early = listen(morning.epochSecond, "morning")
            val late = listen(afternoon.epochSecond, "afternoon")
            val original = history(account) { _, before -> if (before > early.listenedAt) listOf(early) else emptyList() }
            for (broad in broadPeriods) {
                original.plays(7, broad, morning, zone).first()
            }

            val monthly = history(account) { _, before -> if (before > early.listenedAt) listOf(late, early) else emptyList() }
            monthly.plays(7, period, afternoon, zone).first()

            val offline = history(account, canFetch = false) { _, _ -> error("Unexpected network request") }
            for (broad in broadPeriods) {
                val result = offline.plays(7, broad, afternoon, zone).first()
                assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, result.source)
                assertEquals(listOf("afternoon", "morning"), result.plays.map { it.trackId })
            }
        }

    @Test
    fun cachedMonthsServeBroaderPeriodsOffline() =
        runBlocking {
            val previousMonth = WrappedPeriod.Month(period.value.minusMonths(1))
            val previousBounds = previousMonth.bounds(today, zone)
            val online =
                history(account) { _, before ->
                    when (before) {
                        previousBounds.until -> listOf(listen(previousBounds.from, "earlier"))
                        activeCursor -> listOf(listen(bounds.from, "later"))
                        else -> error("Unexpected history cursor")
                    }
                }
            online.plays(7, previousMonth, today.atHour(12), zone).first()
            online.plays(7, period, today.atHour(12), zone).first()

            val offline = history(account, canFetch = false) { _, _ -> error("Unexpected network request") }
            for (broader in listOf(WrappedPeriod.Year(today.year), WrappedPeriod.AllTime)) {
                val result = offline.plays(7, broader, today.atHour(12), zone).first()
                assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, result.source)
                assertEquals(listOf("later", "earlier"), result.plays.map { it.trackId })
                assertFalse(result.fellBackToDevice)
            }

            val otherYear = offline.plays(7, WrappedPeriod.Year(today.year - 1), today.atHour(12), zone).first()
            assertEquals(WrappedHistoryResult(listOf(devicePlay), WrappedHistorySource.DEVICE, fellBackToDevice = true), otherYear)
        }

    @Test
    fun allTimeSnapshotDoesNotMaskDeviceHistoryForAWhollyUncachedPeriod() =
        runBlocking {
            val all = WrappedPeriod.AllTime
            val online =
                history(account) { _, before ->
                    if (before == activeCursor) listOf(listen(bounds.from, "old remote")) else emptyList()
                }
            assertEquals(WrappedHistorySource.LISTENBRAINZ, online.plays(7, all, today.atHour(12), zone).first().source)

            val later = today.plusMonths(1)
            val laterMonth = WrappedPeriod.Month(YearMonth.from(later))
            val offline = history(account) { _, _ -> offline() }
            val result = offline.plays(7, laterMonth, later.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.DEVICE, result.source)
            assertEquals(listOf(devicePlay), result.plays)
            assertTrue(result.fellBackToDevice)
        }

    @Test
    fun unconfiguredUsesDeviceAndSuccessfulEmptyHistoryStaysRemote() =
        runBlocking {
            val unconfigured =
                history(
                    null,
                ) { _, _ -> error("Unexpected network request") }.plays(7, period, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.DEVICE, unconfigured.source)
            assertEquals(listOf(devicePlay), unconfigured.plays)
            assertFalse(unconfigured.fellBackToDevice)

            val empty = history(account) { _, _ -> emptyList() }.plays(7, period, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ, empty.source)
            assertTrue(empty.plays.isEmpty())
            val cached = history(account) { _, _ -> offline() }.plays(7, period, today.atHour(12), zone).first()
            assertEquals(WrappedHistorySource.LISTENBRAINZ_CACHE, cached.source)
            assertTrue(cached.plays.isEmpty())
        }

    @Test
    fun firstYearReusesTheAccountBoundOfflineAndFallsBackForAnotherAccount() =
        runBlocking {
            val now = today.atHour(12)
            val boundary = LocalDate.of(2020, 1, 1).atHour(0).epochSecond
            val api =
                object : ListenBrainzHistoryApi {
                    override suspend fun historyPage(
                        account: ListenBrainzHistoryAccount,
                        before: Long,
                    ): List<HistoryListen> = error("The year picker must not page through history")

                    override suspend fun oldestListen(account: ListenBrainzHistoryAccount): HistoryListen {
                        assertEquals(this@WrappedHistoryTest.account, account)
                        return listen(boundary, "oldest")
                    }
                }
            val localZone = ZoneOffset.ofHours(-1)
            assertEquals(2019, history(account, api = api).firstYear(7, now, localZone, refresh = false).last())

            val offlineApi = ListenBrainzHistoryApi { _, _ -> error("Unexpected network request") }
            val offline = history(account, canFetch = false, api = offlineApi)
            assertEquals(2019, offline.firstYear(7, now, localZone, refresh = false).last())
            val other = history(account.copy(username = "other"), canFetch = false, api = offlineApi)
            assertEquals(2026, other.firstYear(7, now, localZone, refresh = false).last())
        }

    private fun history(
        configured: ListenBrainzHistoryAccount?,
        canFetch: Boolean = true,
        api: ListenBrainzHistoryApi,
    ) = WrappedHistory(
        account = { configured },
        history = ListenBrainzHistoryStore(api, directory.root),
        match = { sourceId, listens ->
            assertEquals(7L, sourceId)
            listens.map { play(it.listenedAt, it.track.trackName) }
        },
        device = device,
        canFetch = { canFetch },
    )

    private fun LocalDate.atHour(hour: Int) = atTime(hour, 0).toInstant(zone)

    private fun offline(): Nothing = throw ListenBrainzException.Network(IOException("offline"))

    private fun listen(
        at: Long,
        title: String,
    ) = HistoryListen(at, ListenTrack(title, "Artist"))

    private fun play(
        at: Long,
        title: String,
    ) = WrappedPlay(at, title, title, "Artist", listenedMs = 1000, trackDurationMs = 1000)
}
