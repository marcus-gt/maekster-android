package com.subtracks.playback

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import coil3.ImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.subtracks.R
import com.subtracks.data.audiomuse.QueueBuilderMood
import com.subtracks.data.audiomuse.RadioMood
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.artistImageKey
import com.subtracks.data.model.coverArtKey
import com.subtracks.data.repo.SourceRepository
import com.subtracks.log.Log
import com.subtracks.ui.components.ArtistArt
import com.subtracks.ui.components.artistArt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Base64

/**
 * Artwork URIs for Android Auto. The car only loads `content://` and `android.resource://` artwork, so covers go through
 * [AutoArtProvider]. A URI carries identity only (kind, source id, the server's id), never a server address, token or
 * credential: the provider resolves it locally.
 */
internal object AutoArtUris {
    const val COVER = "cover"
    const val ARTIST = "artist"

    fun authority(context: Context): String = "${context.packageName}.autoart"

    fun cover(
        context: Context,
        sourceId: Long,
        coverArtId: String,
    ): Uri = build(context, COVER, sourceId, coverArtId)

    fun artist(
        context: Context,
        sourceId: Long,
        artistId: String,
    ): Uri = build(context, ARTIST, sourceId, artistId)

    /** A bundled icon for an action tile. The car draws the vector itself, so no bitmap is generated. */
    fun icon(
        context: Context,
        icon: AutoIcon,
    ): Uri {
        val resources = context.resources
        return Uri
            .Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.packageName)
            .appendPath(resources.getResourceTypeName(icon.drawable))
            .appendPath(resources.getResourceEntryName(icon.drawable))
            .build()
    }

    private fun build(
        context: Context,
        kind: String,
        sourceId: Long,
        id: String,
    ): Uri =
        Uri
            .Builder()
            .scheme(ContentResolver.SCHEME_CONTENT)
            .authority(authority(context))
            .appendPath(kind)
            .appendPath(sourceId.toString())
            .appendPath(id)
            .build()
}

/**
 * The monochrome icons of the car's action tiles (AA-03), the same symbols the phone uses for each action. A genre tile
 * uses [Genres], a decade tile [Decades].
 */
internal enum class AutoIcon(
    @param:DrawableRes val drawable: Int,
) {
    LastBuild(R.drawable.ic_auto_replay),
    BuildPlay(R.drawable.ic_auto_play_arrow),
    Picked(R.drawable.ic_auto_check_circle),
    Genres(R.drawable.ic_auto_category),
    Decades(R.drawable.ic_auto_calendar_month),
    Moods(R.drawable.ic_auto_mood),
    SmartShuffle(R.drawable.ic_auto_shuffle),
    ArtistRadio(R.drawable.ic_auto_person),
    MoodRadio(R.drawable.ic_auto_radio),
    MoodHappy(R.drawable.ic_auto_mood),
    MoodSad(R.drawable.ic_auto_mood_bad),
    MoodRelaxed(R.drawable.ic_widget_mood_chill),
    MoodAggressive(R.drawable.ic_widget_mood_energetic),
    MoodParty(R.drawable.ic_auto_celebration),
    MoodDanceable(R.drawable.ic_auto_music_note),
    RadioNight(R.drawable.ic_widget_mood_night),
    RadioEnergetic(R.drawable.ic_widget_mood_energetic),
    RadioWorkout(R.drawable.ic_widget_mood_workout),
    RadioChill(R.drawable.ic_widget_mood_chill),
    RadioFocus(R.drawable.ic_widget_mood_focus),
    ;

    companion object {
        fun of(mood: QueueBuilderMood): AutoIcon =
            when (mood) {
                QueueBuilderMood.HAPPY -> MoodHappy
                QueueBuilderMood.SAD -> MoodSad
                QueueBuilderMood.RELAXED -> MoodRelaxed
                QueueBuilderMood.AGGRESSIVE -> MoodAggressive
                QueueBuilderMood.PARTY -> MoodParty
                QueueBuilderMood.DANCEABLE -> MoodDanceable
            }

        fun of(mood: RadioMood): AutoIcon =
            when (mood) {
                RadioMood.NIGHT -> RadioNight
                RadioMood.ENERGETIC -> RadioEnergetic
                RadioMood.WORKOUT -> RadioWorkout
                RadioMood.CHILL -> RadioChill
                RadioMood.FOCUS -> RadioFocus
            }
    }
}

/**
 * Renders the artwork behind an [AutoArtUris] URI as a small JPEG in the cache directory, for [AutoArtProvider].
 *
 * Covers resolve through [SourceRepository] like everywhere else (downloaded art first, then the server through the
 * shared Coil cache and its headers). In offline mode the server is never asked: the Coil disk cache still serves what
 * the phone has shown. Artists follow the phone's chain (server image, opt-in external image, cover collage). Unknown,
 * stale or failing ids get the placeholder; nothing here throws.
 */
internal class AutoArtwork(
    private val context: Context,
    private val sources: SourceRepository,
    private val db: SubtracksDatabase,
    private val imageLoader: () -> ImageLoader,
    private val dir: File = context.cacheDir.resolve("autoart"),
    private val sizePx: Int = SIZE_PX,
) {
    private val permits = Semaphore(MAX_PARALLEL)

    suspend fun file(uri: Uri): File =
        try {
            permits.withPermit { withTimeoutOrNull(RENDER_TIMEOUT_MS) { render(uri) } } ?: placeholder()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("auto", "artwork failed: ${e.javaClass.simpleName}")
            placeholder()
        }

    fun placeholder(): File {
        val target = dir.resolve(PLACEHOLDER)
        if (target.exists()) return target
        val bitmap = createBitmap(sizePx, sizePx)
        val canvas = Canvas(bitmap)
        canvas.drawColor(ContextCompat.getColor(context, R.color.widget_art_surface))
        ContextCompat.getDrawable(context, R.drawable.ic_widget_artwork_placeholder)?.run {
            setBounds(0, 0, sizePx, sizePx)
            draw(canvas)
        }
        write(target, bitmap)
        return target
    }

    private suspend fun render(uri: Uri): File? {
        val segments = uri.pathSegments
        if (uri.authority != AutoArtUris.authority(context) || segments.size != 3) return null
        val (kind, source, id) = segments
        val sourceId = source.toLongOrNull() ?: return null
        // A cold start reads the active server from Room first; a URI from another server is stale.
        val active = withTimeoutOrNull(SOURCE_WAIT_MS) { sources.activeSource.first { it != null } }
        if (active != sourceId) return null
        val target = dir.resolve(fileName("$kind/$sourceId/$id"))
        if (target.exists()) return target
        val bitmap =
            when (kind) {
                AutoArtUris.COVER -> cover(sourceId, id)
                AutoArtUris.ARTIST -> artist(sourceId, id)
                else -> null
            } ?: return null
        write(target, bitmap)
        trim()
        return target
    }

    private suspend fun cover(
        sourceId: Long,
        coverArtId: String,
    ): Bitmap? =
        (
            sources.coverArtForSource(sourceId, coverArtId, thumbnail = true)?.let { load(it) }
                ?: cached(coverArtKey(sourceId, coverArtId, thumbnail = true))
                ?: cached(coverArtKey(sourceId, coverArtId, thumbnail = false))
        )?.let(::square)

    private suspend fun artist(
        sourceId: Long,
        artistId: String,
    ): Bitmap? {
        val artist = db.libraryDao().artistOnce(sourceId, artistId) ?: return null
        var art: ArtistArt? = sources.artistArt(artist, forIcon = true)
        while (art != null) {
            art.image?.let { ref -> load(ref) }?.let { return square(it) }
            val covers = art.covers.mapNotNull { load(it) }
            if (covers.isNotEmpty()) return collage(covers)
            art = art.fallback
        }
        return cached(artistImageKey(sourceId, artistId))?.let(::square)
            ?: artist.coverArt?.let { cover(sourceId, it) }
    }

    private suspend fun load(ref: CoverArtRef): Bitmap? {
        val request =
            ImageRequest
                .Builder(context)
                .data(ref.url)
                .memoryCacheKey("${ref.cacheKey}:auto:$sizePx")
                .diskCacheKey(ref.cacheKey)
                .size(sizePx)
                .allowHardware(false)
                .build()
        return (imageLoader().execute(request) as? SuccessResult)?.image?.toBitmap() ?: cached(ref.cacheKey)
    }

    /** What the shared Coil disk cache holds for [key], without any network. */
    private fun cached(key: String): Bitmap? {
        val snapshot = imageLoader().diskCache?.openSnapshot(key) ?: return null
        return snapshot.use { decode(it.data.toFile()) }
    }

    private fun decode(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= sizePx) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun square(image: Bitmap): Bitmap = collage(listOf(image))

    /** One cover fills the tile; two sit side by side; three put the first on the left; four make a 2x2 grid. */
    private fun collage(covers: List<Bitmap>): Bitmap {
        val out = createBitmap(sizePx, sizePx)
        val canvas = Canvas(out)
        val half = sizePx / 2
        val cells =
            when (covers.size) {
                1 -> {
                    listOf(Rect(0, 0, sizePx, sizePx))
                }

                2 -> {
                    listOf(Rect(0, 0, half, sizePx), Rect(half, 0, sizePx, sizePx))
                }

                3 -> {
                    listOf(Rect(0, 0, half, sizePx), Rect(half, 0, sizePx, half), Rect(half, half, sizePx, sizePx))
                }

                else -> {
                    listOf(
                        Rect(0, 0, half, half),
                        Rect(half, 0, sizePx, half),
                        Rect(0, half, half, sizePx),
                        Rect(half, half, sizePx, sizePx),
                    )
                }
            }
        cells.zip(covers).forEach { (cell, image) -> canvas.drawBitmap(image, centerCrop(image, cell), cell, null) }
        return out
    }

    private fun centerCrop(
        image: Bitmap,
        cell: Rect,
    ): Rect {
        val scale = maxOf(cell.width().toFloat() / image.width, cell.height().toFloat() / image.height)
        val width = (cell.width() / scale).toInt().coerceIn(1, image.width)
        val height = (cell.height() / scale).toInt().coerceIn(1, image.height)
        val left = (image.width - width) / 2
        val top = (image.height - height) / 2
        return Rect(left, top, left + width, top + height)
    }

    private fun write(
        target: File,
        bitmap: Bitmap,
    ) {
        dir.mkdirs()
        val partial = File.createTempFile(target.name, ".part", dir)
        try {
            partial.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
            partial.renameTo(target)
        } finally {
            partial.delete()
        }
    }

    /** Keeps the rendered tiles bounded; the oldest go first and render again when asked. */
    private fun trim() {
        val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".jpg") && file.name != PLACEHOLDER }.orEmpty()
        if (files.size <= MAX_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
    }

    private fun fileName(key: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray(Charsets.UTF_8)) + ".jpg"

    private companion object {
        const val SIZE_PX = 320
        const val JPEG_QUALITY = 85
        const val MAX_PARALLEL = 3
        const val MAX_FILES = 400
        const val RENDER_TIMEOUT_MS = 10_000L
        const val SOURCE_WAIT_MS = 3_000L
        const val PLACEHOLDER = "placeholder.jpg"
    }
}
