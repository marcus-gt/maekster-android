package com.subtracks.playback

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import coil3.ImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.subtracks.BuildConfig
import com.subtracks.data.repo.SourceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

private const val ARTWORK_SIZE = 512

/**
 * The playing track's artwork URI. With a source it is the car's `content://` artwork URI ([AutoArtUris.cover], served
 * by [AutoArtProvider]): Android Auto only loads `content://` or `android.resource://` artwork for the playing item, and
 * its small media card (beside the map) shows nothing otherwise. The session's [CoverArtBitmapLoader] reads both forms.
 */
object CoverArtArtwork {
    const val SCHEME = "subtracks-cover"

    /** The same authority as [AutoArtUris.authority]; the manifest declares `${applicationId}.autoart`. */
    private const val PROVIDER_AUTHORITY = "${BuildConfig.APPLICATION_ID}.autoart"

    fun uri(
        coverArtId: String,
        sourceId: Long? = null,
    ): Uri =
        if (sourceId != null) {
            Uri
                .Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(PROVIDER_AUTHORITY)
                .appendPath(AutoArtUris.COVER)
                .appendPath(sourceId.toString())
                .appendPath(coverArtId)
                .build()
        } else {
            Uri
                .Builder()
                .scheme(SCHEME)
                .authority("cover")
                .appendPath(coverArtId)
                .build()
        }

    fun coverArtId(uri: Uri): String? =
        when {
            uri.scheme == SCHEME -> uri.lastPathSegment?.takeIf { it.isNotEmpty() }
            isProviderCover(uri) -> uri.pathSegments[2].takeIf { it.isNotEmpty() }
            else -> null
        }

    fun sourceId(uri: Uri): Long? =
        when {
            uri.scheme == SCHEME -> uri.getQueryParameter("source")?.toLongOrNull()
            isProviderCover(uri) -> uri.pathSegments[1].toLongOrNull()
            else -> null
        }

    private fun isProviderCover(uri: Uri): Boolean =
        uri.scheme == ContentResolver.SCHEME_CONTENT &&
            uri.authority == PROVIDER_AUTHORITY &&
            uri.pathSegments.size == 3 &&
            uri.pathSegments[0] == AutoArtUris.COVER
}

@OptIn(UnstableApi::class)
class CoverArtBitmapLoader(
    private val context: Context,
    private val sourceRepository: SourceRepository,
    private val imageLoader: ImageLoader,
) : BitmapLoader {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun supportsMimeType(mimeType: String): Boolean = Util.isBitmapFactorySupportedMimeType(mimeType)

    fun shutdown() {
        scope.cancel()
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val coverArtId =
            CoverArtArtwork.coverArtId(uri)
                ?: return Futures.immediateFailedFuture(IllegalArgumentException("Unsupported artwork URI: $uri"))
        val source = CoverArtArtwork.sourceId(uri)
        val ref =
            (
                if (source == null) {
                    sourceRepository.coverArt(coverArtId, thumbnail = true)
                } else {
                    sourceRepository.coverArtForSource(source, coverArtId, thumbnail = true)
                }
            ) ?: return Futures.immediateFailedFuture(IllegalStateException("No source for artwork"))
        val future = SettableFuture.create<Bitmap>()
        val request =
            ImageRequest
                .Builder(context)
                .data(ref.url)
                .memoryCacheKey(ref.cacheKey)
                .diskCacheKey(ref.cacheKey)
                .size(ARTWORK_SIZE)
                .allowHardware(false)
                .build()
        scope.launch {
            try {
                val bitmap = (imageLoader.execute(request) as? SuccessResult)?.image?.toBitmap()
                if (bitmap == null) {
                    future.setException(IllegalStateException("No bitmap for ${ref.cacheKey}"))
                } else {
                    future.set(bitmap)
                }
            } catch (e: Exception) {
                future.setException(e)
            }
        }
        return future
    }

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
        val future = SettableFuture.create<Bitmap>()
        scope.launch {
            try {
                val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size)
                if (bitmap == null) {
                    future.setException(IllegalArgumentException("Could not decode artwork"))
                } else {
                    future.set(bitmap)
                }
            } catch (e: Exception) {
                future.setException(e)
            }
        }
        return future
    }
}
