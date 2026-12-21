package com.subtracks.data.musicassistant

import androidx.paging.PagingSource
import androidx.paging.PagingState

internal class CastQueuePagingSource(
    private val api: MusicAssistantApi,
    private val mapper: CastQueueMapper,
    private val sourceId: Long,
    private val queueId: String,
) : PagingSource<Int, CastQueueItem>() {
    override fun getRefreshKey(state: PagingState<Int, CastQueueItem>): Int? {
        val page = state.anchorPosition?.let(state::closestPageToPosition) ?: return null
        return page.prevKey?.plus(PAGE_SIZE) ?: 0
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, CastQueueItem> {
        val offset = params.key ?: 0
        return try {
            val items = api.queueItems(queueId, limit = PAGE_SIZE, offset = offset)
            LoadResult.Page(
                data = mapper.map(sourceId, items),
                prevKey = if (offset == 0) null else (offset - PAGE_SIZE).coerceAtLeast(0),
                nextKey = if (items.size < PAGE_SIZE) null else offset + PAGE_SIZE,
            )
        } catch (failure: MusicAssistantException) {
            LoadResult.Error(failure)
        }
    }

    companion object {
        const val PAGE_SIZE = 200
    }
}
