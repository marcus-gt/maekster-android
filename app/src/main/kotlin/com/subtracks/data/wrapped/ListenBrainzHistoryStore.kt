package com.subtracks.data.wrapped

import android.util.AtomicFile
import com.subtracks.data.listenbrainz.HistoryListen
import com.subtracks.data.listenbrainz.ListenBrainzException
import com.subtracks.data.listenbrainz.ListenBrainzHistoryAccount
import com.subtracks.data.listenbrainz.ListenBrainzHistoryApi
import com.subtracks.data.listenbrainz.ListenTrack
import com.subtracks.data.listenbrainz.optionalText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal class ListenBrainzHistoryStore(
    private val api: ListenBrainzHistoryApi,
    private val directory: File,
) {
    private val lock = Mutex()

    suspend fun load(
        account: ListenBrainzHistoryAccount,
        bounds: WrappedBounds,
        cachePeriod: String,
        finalized: Boolean,
        refresh: Boolean,
        canFetch: Boolean,
        enclosingYear: String?,
        allTimeFallback: String?,
        monthFallbacks: Sequence<WrappedBounds>,
    ): HistorySnapshot? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val file = cacheFile(account, cachePeriod)
                val cached = read(file)
                if (finalized && !refresh && cached?.finalized == true) {
                    return@withLock cached.within(bounds)
                }

                val year by lazy { enclosingYear?.let { read(cacheFile(account, it)) } }
                if (finalized && !refresh) {
                    year?.takeIf { it.finalized }?.let { return@withLock it.within(bounds) }
                }

                val fetched =
                    if (canFetch) {
                        val previous =
                            cached
                                ?.takeIf { !finalized && !refresh && it.coveredUntil != null }
                                ?.within(bounds)
                                ?.listens
                                .orEmpty()
                        try {
                            val from = previous.maxOfOrNull { it.listenedAt } ?: bounds.from
                            mergeListens(fetch(account, bounds.copy(from = from)), previous)
                        } catch (_: ListenBrainzException) {
                            null
                        }
                    } else {
                        null
                    }
                if (fetched == null) {
                    val periodSnapshot =
                        listOfNotNull(cached, year)
                            .filter { it.overlaps(bounds) }
                            .maxByOrNull { it.coverageFor(bounds) }
                    if (periodSnapshot != null && periodSnapshot.coverageFor(bounds) >= bounds.until) {
                        return@withLock periodSnapshot.within(bounds)
                    }
                    val allTime = allTimeFallback?.let { read(cacheFile(account, it)) }
                    val best =
                        listOfNotNull(periodSnapshot, allTime)
                            .filter { it.overlaps(bounds) }
                            .maxByOrNull { it.coverageFor(bounds) }
                    val missingFrom = best?.coveredUntil ?: if (best == null) bounds.from else bounds.until
                    val recentMonths =
                        if (missingFrom < bounds.until) {
                            cachedMonths(account, bounds.copy(from = missingFrom), monthFallbacks)
                        } else {
                            null
                        }
                    val broad = best?.within(bounds)
                    return@withLock when {
                        recentMonths == null -> broad
                        broad == null -> recentMonths
                        else -> HistorySnapshot(mergeListens(recentMonths.listens, broad.listens), cached = true)
                    }
                }
                save(file, fetched, finalized, bounds.until)
                HistorySnapshot(fetched, cached = false)
            }
        }

    suspend fun oldestListenAt(
        account: ListenBrainzHistoryAccount,
        canFetch: Boolean,
        refresh: Boolean,
    ): Long? =
        withContext(Dispatchers.IO) {
            val file = cacheFile(account, "oldest")
            val cached = read(file)?.listens?.firstOrNull()?.listenedAt
            if (!canFetch || (cached != null && !refresh)) return@withContext cached

            val oldest =
                try {
                    api.oldestListen(account)
                } catch (_: ListenBrainzException) {
                    return@withContext cached
                }
            if (oldest != null || cached != null) {
                save(file, listOfNotNull(oldest), finalized = false, coveredUntil = 0)
            }
            oldest?.listenedAt
        }

    private fun cachedMonths(
        account: ListenBrainzHistoryAccount,
        bounds: WrappedBounds,
        monthFallbacks: Sequence<WrappedBounds>,
    ): HistorySnapshot? {
        var found = false
        val listens =
            buildList {
                for (monthBounds in monthFallbacks.takeWhile { it.until > bounds.from }) {
                    val month = read(cacheFile(account, monthBounds.cacheKey()))?.takeIf { it.overlaps(bounds) } ?: continue
                    found = true
                    addAll(month.within(bounds).listens)
                }
            }
        return if (found) HistorySnapshot(listens, cached = true) else null
    }

    private fun mergeListens(
        newer: List<HistoryListen>,
        older: List<HistoryListen>,
    ): List<HistoryListen> =
        (newer + older)
            .distinctBy { Triple(it.listenedAt, it.track.trackName, it.track.artistName) }
            .sortedByDescending { it.listenedAt }

    private fun cacheFile(
        account: ListenBrainzHistoryAccount,
        period: String,
    ): AtomicFile {
        val key = JSONArray(listOf(account.root, account.username, period)).toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        return AtomicFile(File(directory, digest.joinToString("") { "%02x".format(it) } + ".json"))
    }

    private suspend fun fetch(
        account: ListenBrainzHistoryAccount,
        bounds: WrappedBounds,
    ): List<HistoryListen> {
        val listens = mutableListOf<HistoryListen>()
        var before = bounds.until
        while (before > bounds.from) {
            val page = page(account, before)
            if (page.isEmpty()) break
            listens += page.filter { it.listenedAt in bounds.from until before }
            val oldest = page.minOf { it.listenedAt }
            if (oldest >= before) {
                throw ListenBrainzException.Decoding(IOException("ListenBrainz history cursor did not advance"))
            }
            before = oldest
        }
        return listens
    }

    private suspend fun page(
        account: ListenBrainzHistoryAccount,
        before: Long,
    ): List<HistoryListen> {
        repeat(3) {
            try {
                return api.historyPage(account, before)
            } catch (failure: ListenBrainzException.RateLimited) {
                delay((failure.retryAfterSeconds ?: 5).coerceIn(1, 60) * 1000)
            }
        }
        return api.historyPage(account, before)
    }

    private fun read(file: AtomicFile): StoredHistory? =
        try {
            val contents = file.readFully().decodeToString()
            val snapshot = if (contents.startsWith('[')) null else JSONObject(contents)
            val json = snapshot?.getJSONArray("listens") ?: JSONArray(contents)
            val listens =
                List(json.length()) { index ->
                    val row = json.getJSONObject(index)
                    HistoryListen(
                        listenedAt = row.getLong("at"),
                        track =
                            ListenTrack(
                                trackName = row.getString("title"),
                                artistName = row.getString("artist"),
                                releaseName = row.optionalText("album"),
                                durationMs = if (row.isNull("duration")) null else row.getLong("duration"),
                            ),
                        recordingId = row.optionalText("recording"),
                    )
                }
            StoredHistory(
                listens,
                finalized = snapshot?.optBoolean("finalized") == true,
                coveredUntil = snapshot?.optLong("coveredUntil", Long.MIN_VALUE)?.takeUnless { it == Long.MIN_VALUE },
            )
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }

    private fun save(
        file: AtomicFile,
        listens: List<HistoryListen>,
        finalized: Boolean,
        coveredUntil: Long,
    ) {
        val json = JSONArray()
        for (listen in listens) {
            json.put(
                JSONObject()
                    .put("at", listen.listenedAt)
                    .put("title", listen.track.trackName)
                    .put("artist", listen.track.artistName)
                    .put("album", listen.track.releaseName)
                    .put("duration", listen.track.durationMs)
                    .put("recording", listen.recordingId),
            )
        }
        val output =
            try {
                file.startWrite()
            } catch (_: IOException) {
                return
            }
        try {
            val snapshot = JSONObject().put("finalized", finalized).put("coveredUntil", coveredUntil).put("listens", json)
            output.write(snapshot.toString().encodeToByteArray())
            file.finishWrite(output)
        } catch (_: IOException) {
            file.failWrite(output)
        }
    }

    private data class StoredHistory(
        val listens: List<HistoryListen>,
        val finalized: Boolean,
        val coveredUntil: Long?,
    ) {
        fun overlaps(bounds: WrappedBounds) = coveredUntil == null || bounds.from < coveredUntil

        fun coverageFor(bounds: WrappedBounds) = minOf(coveredUntil ?: Long.MIN_VALUE, bounds.until)

        fun within(bounds: WrappedBounds) =
            HistorySnapshot(listens.filter { it.listenedAt in bounds.from until bounds.until }, cached = true)
    }
}

internal data class HistorySnapshot(
    val listens: List<HistoryListen>,
    val cached: Boolean,
)
