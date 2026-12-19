package com.dhiye.paperfiles.fs

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.util.Locale

/**
 * Minimal stand-in for AndroidX FileProvider, so the app needs no library at all.
 *
 * It is not exported: another app can only read a file after we hand it a one-off URI
 * permission while opening that exact file.
 */
class FileShareProvider : ContentProvider() {

    companion object {
        fun uriFor(context: Context, file: File): Uri = Uri.Builder()
            .scheme("content")
            .authority(context.packageName + ".files")
            .path(file.absolutePath)
            .build()
    }

    private fun fileOf(uri: Uri) = File(requireNotNull(uri.path))

    override fun onCreate() = true

    override fun getType(uri: Uri): String {
        val ext = fileOf(uri).name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return FileTypes.mimeFor(ext)
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor {
        val file = fileOf(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = arrayOfNulls<Any>(columns.size)
        columns.forEachIndexed { i, column ->
            row[i] = when (column) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        return MatrixCursor(columns, 1).apply { addRow(row) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(fileOf(uri), ParcelFileDescriptor.parseMode(mode))

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
