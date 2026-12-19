package com.dhiye.paperfiles.fs

import android.webkit.MimeTypeMap
import com.dhiye.paperfiles.R

object FileTypes {

    private val icons = HashMap<String, Int>().apply {
        fun put(icon: Int, vararg exts: String) = exts.forEach { this[it] = icon }
        put(R.drawable.ic_file_book, "epub", "pdf", "mobi", "azw", "azw3", "kfx", "fb2", "djvu", "djv", "cbz", "cbr", "chm")
        put(R.drawable.ic_file_text, "txt", "md", "rtf", "doc", "docx", "odt", "html", "htm", "log", "csv")
        put(R.drawable.ic_file_image, "jpg", "jpeg", "png", "gif", "bmp", "webp", "svg", "heic", "tif", "tiff")
        put(R.drawable.ic_file_audio, "mp3", "flac", "ogg", "oga", "wav", "m4a", "m4b", "aac", "opus", "wma")
        put(R.drawable.ic_file_video, "mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v")
        put(R.drawable.ic_file_archive, "zip", "rar", "7z", "tar", "gz", "bz2", "xz")
        put(R.drawable.ic_file_code, "json", "xml", "js", "ts", "py", "kt", "java", "c", "h", "cpp", "css", "sh", "yml", "yaml", "toml")
        put(R.drawable.ic_file_apk, "apk")
    }

    /** Types the platform's MIME table often does not know on e-readers. */
    private val extraMimes = mapOf(
        "epub" to "application/epub+zip",
        "mobi" to "application/x-mobipocket-ebook",
        "azw" to "application/vnd.amazon.ebook",
        "azw3" to "application/vnd.amazon.ebook",
        "fb2" to "application/x-fictionbook+xml",
        "djvu" to "image/vnd.djvu",
        "djv" to "image/vnd.djvu",
        "cbz" to "application/x-cbz",
        "cbr" to "application/x-cbr",
        "md" to "text/markdown",
    )

    fun iconFor(item: FileItem): Int =
        if (item.isDir) R.drawable.ic_folder else icons[item.ext] ?: R.drawable.ic_file

    fun mimeFor(ext: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: extraMimes[ext] ?: "*/*"
}
