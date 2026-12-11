package com.subtracks.data.listenbrainz

import org.json.JSONObject

data class ListenBrainzHistoryAccount(
    val root: String,
    val username: String,
)

data class HistoryListen(
    val listenedAt: Long,
    val track: ListenTrack,
    val recordingId: String? = null,
)

fun interface ListenBrainzHistoryApi {
    suspend fun historyPage(
        account: ListenBrainzHistoryAccount,
        before: Long,
    ): List<HistoryListen>

    suspend fun oldestListen(account: ListenBrainzHistoryAccount): HistoryListen? = null
}

internal fun JSONObject.optionalText(key: String): String? = if (isNull(key)) null else getString(key).takeIf { it.isNotBlank() }
