package pl.rycerz.wpisnik.devicetest

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** A sender in a different UID from the installed app. Only the synthetic fixtures can be granted. */
class PhotoProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = when (uri.encodedPath) {
        "/turn.jpg" -> "image/jpeg"
        "/small.heic" -> "image/heic"
        "/small.avif" -> "image/avif"
        "/large.png" -> "image/png"
        "/loop.gif" -> "image/gif"
        else -> null
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r" || getType(uri) == null) throw FileNotFoundException()
        val file = File(requireNotNull(context).cacheDir, requireNotNull(uri.lastPathSegment))
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) =
        throw UnsupportedOperationException()
}
