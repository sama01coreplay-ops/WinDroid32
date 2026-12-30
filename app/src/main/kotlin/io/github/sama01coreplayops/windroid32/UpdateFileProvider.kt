package io.github.sama01coreplayops.windroid32

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal read-only [ContentProvider] that hands downloaded self-update APKs inside
 * `cacheDir/updates/` to Android's package installer without requiring external libraries.
 */
class UpdateFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun resolveApk(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("no context")
        val dir = File(ctx.cacheDir, AppUpdater.UPDATES_DIR).canonicalFile
        val name = uri.lastPathSegment?.takeIf { it.endsWith(".apk") && !it.contains('/') && !it.contains("..") }
            ?: throw FileNotFoundException("invalid update URI: $uri")
        val file = File(dir, name).canonicalFile
        if (file.parentFile != dir || !file.isFile) throw FileNotFoundException(name)
        return file
    }

    override fun getType(uri: Uri): String = APK_MIME

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor {
        val file = resolveApk(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val outCols = ArrayList<String>(cols.size)
        val outVals = ArrayList<Any?>(cols.size)
        for (c in cols) {
            when (c) {
                OpenableColumns.DISPLAY_NAME -> {
                    outCols += c
                    outVals += file.name
                }
                OpenableColumns.SIZE -> {
                    outCols += c
                    outVals += file.length()
                }
            }
        }
        return MatrixCursor(outCols.toTypedArray(), 1).apply { addRow(outVals.toTypedArray()) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only provider")
        return ParcelFileDescriptor.open(resolveApk(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0

    companion object {
        const val APK_MIME = "application/vnd.android.package-archive"

        fun uriFor(context: Context, file: File): Uri = Uri.Builder()
            .scheme("content")
            .authority("${context.packageName}.updates")
            .appendPath(file.name)
            .build()
    }
}
