package com.dhiye.paperfiles.fs

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files

/** Blocking file operations. Always call these off the main thread. */
object FileOps {

    fun isValidName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\u0000' }

    /** True when [child] is [parent] itself or lives somewhere below it. */
    fun isInside(child: File, parent: File): Boolean {
        val c = child.canonicalPath
        val p = parent.canonicalPath
        return c == p || c.startsWith(p + File.separator)
    }

    /** "book.epub" -> "book (1).epub" when the plain name is taken. */
    fun uniqueTarget(dir: File, name: String): File {
        var target = File(dir, name)
        if (!target.exists()) return target
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 1
        while (target.exists()) {
            target = File(dir, "$base ($n)$ext")
            n++
        }
        return target
    }

    fun delete(file: File): Boolean {
        // Never walk through a symlink: only remove the link itself.
        if (file.isDirectory && !Files.isSymbolicLink(file.toPath())) {
            file.listFiles()?.forEach { if (!delete(it)) return false }
        }
        return file.delete()
    }

    fun copy(src: File, destDir: File): Boolean = copyTo(src, uniqueTarget(destDir, src.name))

    fun move(src: File, destDir: File): Boolean {
        if (src.parentFile?.canonicalPath == destDir.canonicalPath) return true
        val target = uniqueTarget(destDir, src.name)
        // A rename is instant on the same volume; across volumes fall back to copy + delete.
        if (src.renameTo(target)) return true
        return copyTo(src, target) && delete(src)
    }

    private fun copyTo(src: File, target: File): Boolean {
        if (src.isDirectory) {
            if (!target.mkdirs()) return false
            val children = src.listFiles() ?: return false
            for (child in children) {
                if (!copyTo(child, File(target, child.name))) return false
            }
            return true
        }
        return try {
            FileInputStream(src).channel.use { input ->
                FileOutputStream(target).channel.use { output ->
                    val size = input.size()
                    var pos = 0L
                    while (pos < size) pos += input.transferTo(pos, size - pos, output)
                }
            }
            target.setLastModified(src.lastModified())
            true
        } catch (e: Exception) {
            target.delete() // do not leave half a file behind
            false
        }
    }
}
