package com.subtracks.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ControllerInfo
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import com.subtracks.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

/**
 * What the driver sees when a car tap or button can't start: the reason an [AutoPlayException] carries, "no longer in
 * your library" for a stale or unknown item, else a generic try again. Android Auto shows it as a short message.
 */
@OptIn(UnstableApi::class)
internal fun driverError(
    context: Context,
    error: Throwable,
): SessionError {
    val (code, message) =
        when (error) {
            is AutoPlayException -> SessionError.ERROR_UNKNOWN to error.messageRes
            is IllegalArgumentException, is NoSuchElementException -> SessionError.ERROR_BAD_VALUE to R.string.auto_item_unavailable
            else -> SessionError.ERROR_UNKNOWN to R.string.auto_play_failed
        }
    return SessionError(code, context.getString(message))
}

@OptIn(UnstableApi::class)
internal open class AutoLibraryCallback(
    private val context: Context,
    private val scope: CoroutineScope,
    private val router: AutoPlayRouter,
) : MediaLibrarySession.Callback {
    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        router.prepareResume()
        return Futures.immediateFuture(LibraryResult.ofItem(browseItem("root", context.getString(R.string.app_name)), params))
    }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        if (mediaId == "root") {
            return Futures.immediateFuture(LibraryResult.ofItem(browseItem("root", context.getString(R.string.app_name)), null))
        }
        return request { publish ->
            val item = router.item(context, mediaId)
            publish(if (item == null) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE) else LibraryResult.ofItem(item, null))
        }
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
        request { publish ->
            val children = router.children(context, parentId)
            val offset = (page.toLong() * pageSize).coerceAtMost(children.size.toLong()).toInt()
            publish(LibraryResult.ofItemList(children.drop(offset).take(pageSize), params))
        }

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: ControllerInfo,
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaItemsWithStartPosition> {
        val item = mediaItems.singleOrNull()
        val search = item?.requestMetadata?.searchQuery
        if (item == null || item.localConfiguration != null || (search == null && item.mediaId.isEmpty()) ||
            item.requestMetadata.mediaUri != null
        ) {
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }
        return request { publish ->
            try {
                // "Play <something> on maekster" arrives as a search query (AA-05b); a tap as a browse id.
                if (search != null) {
                    router.playFromSearch(search, item.requestMetadata.extras, publish)
                } else {
                    router.play(item.mediaId, publish)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // The failed future alone shows the car nothing useful; the session error carries the reason.
                mediaSession.sendError(controller, driverError(context, error))
                throw error
            }
        }
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        query: String,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> =
        request { publish ->
            val count = router.search(context, query).size
            publish(LibraryResult.ofVoid())
            session.notifySearchResultChanged(browser, query, count, params)
        }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
        request { publish ->
            val results = router.search(context, query)
            val offset = (page.toLong() * pageSize).coerceAtMost(results.size.toLong()).toInt()
            publish(LibraryResult.ofItemList(results.drop(offset).take(pageSize), params))
        }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: ControllerInfo,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaItemsWithStartPosition> = request { publish -> router.resume(isForPlayback, publish) }

    private fun <T : Any> request(block: suspend ((T) -> Unit) -> Unit): ListenableFuture<T> {
        val result = SettableFuture.create<T>()
        // Post so Media3 has registered its application-thread listener before the window is published.
        val work = scope.async(Dispatchers.Main) { block { check(result.set(it)) } }
        work.invokeOnCompletion { error ->
            if (error != null) result.setException(error)
        }
        result.addListener({ if (result.isCancelled) work.cancel() }, MoreExecutors.directExecutor())
        return result
    }
}
