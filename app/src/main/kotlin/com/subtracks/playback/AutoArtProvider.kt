package com.subtracks.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.koin.core.context.GlobalContext
import java.io.FileNotFoundException

/**
 * Serves Android Auto's browse artwork ([AutoArtUris]) as small read-only JPEGs. Exported because the car's host app
 * reads the URIs itself, but read-only and identity-only: it hands out artwork the phone already shows, and nothing
 * in a URI or a response reveals the server address or its credentials.
 */
class AutoArtProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read-only")
        // Called on a binder thread, never the main one; the application (and Koin) is up before any call arrives.
        val artwork = GlobalContext.get().get<AutoArtwork>()
        val file = runBlocking(Dispatchers.IO) { artwork.file(uri) }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
