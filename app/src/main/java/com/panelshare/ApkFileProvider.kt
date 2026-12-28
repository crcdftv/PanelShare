package com.panelshare

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Provider minimo para servir o APK baixado como content:// URI.
 *
 * O Android proibe file:// URIs em intents (FileUriExposedException) e o
 * projeto nao usa AndroidX, onde estaria o FileProvider. Este provider
 * implementa apenas o necessario para o instalador abrir o arquivo.
 */
class ApkFileProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw UnsupportedOperationException("modo de abertura nao suportado: $mode")
        }
        val file = resolve(uri) ?: throw FileNotFoundException("APK inexistente")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = MIME_TYPE

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val file = resolve(uri) ?: throw FileNotFoundException("APK inexistente")
        val cursor = MatrixCursor(arrayOf("_display_name", "_size"), 1)
        cursor.addRow(arrayOf(file.name, file.length()))
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    /** Resolve o segmento do path para um arquivo do cache, bloqueando traversal. */
    private fun resolve(uri: Uri): File? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment ?: return null
        if (!SAFE_NAME.matches(name)) return null
        val file = File(ctx.cacheDir, name)
        return if (file.isFile) file else null
    }

    companion object {
        const val MIME_TYPE = "application/vnd.android.package-archive"
        private const val AUTHORITY_SUFFIX = ".apkfile"
        private val SAFE_NAME = Regex("[A-Za-z0-9._-]+")

        fun uriFor(context: Context, file: File): Uri {
            return Uri.Builder()
                .scheme("content")
                .authority(context.packageName + AUTHORITY_SUFFIX)
                .appendPath(file.name)
                .build()
        }
    }
}
