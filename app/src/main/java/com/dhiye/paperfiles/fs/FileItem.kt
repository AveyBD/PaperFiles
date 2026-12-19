package com.dhiye.paperfiles.fs

import java.io.File
import java.util.Locale

/**
 * One entry in a folder.
 *
 * Size and date are read lazily: on a slow SD card every `stat` call costs time, so we only
 * pay for the handful of rows that are actually on the current page (unless the user sorts
 * by size or date, which needs them all).
 */
class FileItem(val file: File) {
    val name: String = file.name
    val isDir: Boolean = file.isDirectory

    val size: Long by lazy(LazyThreadSafetyMode.NONE) { if (isDir) 0L else file.length() }
    val modified: Long by lazy(LazyThreadSafetyMode.NONE) { file.lastModified() }
    val ext: String by lazy(LazyThreadSafetyMode.NONE) {
        if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    }
}
