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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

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
            val parent =
                when {
                    mediaId == "home" || mediaId == "library" -> {
                        "root"
                    }

                    mediaId.startsWith("act/play/") -> {
                        mediaId.removePrefix("act/play/")
                    }

                    mediaId.startsWith("song/") -> {
                        val parts = mediaId.split('/')
                        if (parts.size == 6) "album/${parts[1]}/${parts[4]}" else null
                    }

                    else -> {
                        "home"
                    }
                }
            val item = parent?.let { router.children(context, it) }?.firstOrNull { it.mediaId == mediaId }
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
        if (item == null || item.localConfiguration != null || item.requestMetadata.searchQuery != null ||
            item.requestMetadata.mediaUri != null
        ) {
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }
        return request { publish -> router.play(item.mediaId, publish) }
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
