package com.subtracks.ui.discover

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import com.subtracks.R
import com.subtracks.data.wrapped.WrappedRecap
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal fun createWrappedShareIntent(
    context: Context,
    year: Int,
    recap: WrappedRecap,
): Intent {
    val directory = File(context.cacheDir, "wrapped_shares")
    if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
        throw IOException("Could not create the Wrapped share directory")
    }
    val oldest = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
    directory.listFiles()?.filter { it.lastModified() < oldest }?.forEach { it.delete() }

    val bitmap = createBitmap(1080, 1920)
    try {
        drawWrappedShareCard(context, Canvas(bitmap), year, recap)
        val file = File.createTempFile("maekster-wrapped-$year-", ".png", directory)
        try {
            file.outputStream().use {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                    throw IOException("Could not encode the Wrapped share card")
                }
            }
        } catch (error: IOException) {
            file.delete()
            throw error
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send =
            Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(context.contentResolver, "Wrapped", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        return Intent.createChooser(send, null)
    } finally {
        bitmap.recycle()
    }
}

private fun drawWrappedShareCard(
    context: Context,
    canvas: Canvas,
    year: Int,
    recap: WrappedRecap,
) {
    canvas.scale(3f, 3f)
    val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG)
    val colors = wrappedGradient(year).map { it.toArgb() }.toIntArray()
    paint.shader = LinearGradient(0f, 0f, 360f, 640f, colors, null, Shader.TileMode.CLAMP)
    canvas.drawRect(0f, 0f, 360f, 640f, paint)
    paint.shader = null
    paint.color = 0x44000000
    canvas.drawRect(0f, 0f, 360f, 640f, paint)

    fun text(
        value: String,
        x: Float,
        y: Float,
        size: Float,
        bold: Boolean = false,
        centered: Boolean = false,
        muted: Boolean = false,
    ) {
        paint.color = if (muted) 0xffeee4fa.toInt() else Color.WHITE
        paint.textSize = size
        paint.typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        val width = if (centered) 280 else 248
        val layout =
            StaticLayout.Builder
                .obtain(value, 0, value.length, paint, width)
                .setAlignment(if (centered) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
                .setMaxLines(1)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setIncludePad(false)
                .build()
        canvas.withTranslation(x, y) { layout.draw(this) }
    }

    text(year.toString(), 40f, 94f, 96f, bold = true, centered = true)
    text(context.getString(R.string.wrapped_share_heading), 40f, 196f, 42f, bold = true, centered = true)

    val rows =
        buildList {
            add(
                context.getString(R.string.wrapped_minutes, recap.listenedMs / 60_000) to
                    context.getString(R.string.wrapped_minutes_listened),
            )
            recap.topTracks.firstOrNull()?.let { add(it.title to it.artistName) }
            recap.topArtists.firstOrNull()?.let { add(it.title to context.getString(R.string.wrapped_share_top_artist)) }
            recap.dominantGenre?.let { add(it to context.getString(R.string.wrapped_share_top_genre)) }
        }
    rows.forEachIndexed { index, (value, label) ->
        val top = 390f - rows.size * 26f + index * 52f
        paint.color = 0xffeee4fa.toInt()
        canvas.drawRoundRect(40f, top + 3f, 43f, top + 32f, 1.5f, 1.5f, paint)
        text(value, 56f, top, 20f, bold = true)
        text(label, 56f, top + 23f, 13f, muted = true)
    }
    text("maekster", 40f, 573f, 16f, bold = true, centered = true, muted = true)
}
