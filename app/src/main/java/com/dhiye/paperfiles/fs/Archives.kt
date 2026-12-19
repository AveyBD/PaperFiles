package com.dhiye.paperfiles.fs

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Blocking archive operations. Always call these off the main thread. */
object Archives {

    /** Progress callback: [done] of [total] entries handled. Called on the worker thread; may be called often. */
    fun interface Progress { fun update(done: Int, total: Int) }

    private const val BUFFER = 64 * 1024

    // Longest first, so "a.tar.gz" matches ".tar.gz" and not ".gz".
    private val SUFFIXES = listOf(".tar.gz", ".tgz", ".tar", ".zip", ".cbz", ".gz")

    private fun suffixOf(name: String): String? {
        val n = name.lowercase(Locale.ROOT)
        return SUFFIXES.firstOrNull { n.endsWith(it) && n.length > it.length }
    }

    fun canExtract(name: String): Boolean = suffixOf(name) != null

    fun baseName(name: String): String {
        val suffix = suffixOf(name) ?: return name
        return name.substring(0, name.length - suffix.length)
    }

    fun extract(archive: File, destDir: File, progress: Progress? = null): Int = try {
        if (!destDir.isDirectory && !destDir.mkdirs()) {
            -1
        } else {
            val sink = Sink(destDir)
            when (suffixOf(archive.name)) {
                ".tar" -> extractTar(BufferedInputStream(FileInputStream(archive), BUFFER), sink, progress)
                ".tar.gz", ".tgz" -> extractTar(GZIPInputStream(FileInputStream(archive), BUFFER), sink, progress)
                ".gz" -> GZIPInputStream(FileInputStream(archive), BUFFER).use { input ->
                    sink.file(baseName(archive.name), input, archive.lastModified())
                    progress?.update(1, 1)
                    if (sink.failed == 0) 0 else -1
                }
                else -> extractZip(archive, sink, progress)
            }
        }
    } catch (e: Exception) {
        -1
    }

    /** Writes entries below one root folder, refusing anything that would land outside it. */
    private class Sink(root: File) {
        val rootDir: File = root.canonicalFile
        val buf = ByteArray(BUFFER) // one buffer for the whole archive
        var failed = 0

        /** Maps an archive path to a file inside the root, or null when the path is unsafe. */
        fun resolve(path: String): File? {
            val clean = path.replace('\\', '/') // old Windows zips use backslashes
            // Absolute paths ("/etc/x", "C:/x") would escape the target folder.
            if (clean.startsWith("/") || (clean.length > 1 && clean[1] == ':')) return null
            if (clean.contains('\u0000')) return null
            val parts = clean.split('/').filter { it.isNotEmpty() && it != "." }
            // Zip-slip: a ".." segment can climb out of the root; refuse rather than normalise.
            if (parts.isEmpty() || parts.any { it == ".." }) return null
            val file = File(rootDir, parts.joinToString(File.separator))
            // Canonical check also catches existing symlinked folders that point outside the root.
            return if (FileOps.isInside(file, rootDir) && file != rootDir) file else null
        }

        fun dir(path: String, time: Long) {
            if (path.split('/', '\\').all { it.isEmpty() || it == "." }) return // "./" is the root itself
            val dir = resolve(path)
            if (dir == null || Files.isSymbolicLink(dir.toPath()) || !(dir.isDirectory || dir.mkdirs())) {
                failed++
                return
            }
            if (time > 0) dir.setLastModified(time)
        }

        fun file(path: String, input: InputStream, time: Long) {
            val dest = resolve(path)
            val parent = dest?.parentFile
            // Never write through a symlink, not even a dangling one (exists() is false for those).
            if (dest == null || parent == null || Files.isSymbolicLink(dest.toPath()) ||
                !(parent.isDirectory || parent.mkdirs())
            ) {
                failed++
                return
            }
            // Never overwrite: a second copy gets "name (1).ext".
            val target = if (dest.exists()) FileOps.uniqueTarget(parent, dest.name) else dest
            try {
                FileOutputStream(target).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                if (time > 0) target.setLastModified(time)
            } catch (e: Exception) {
                target.delete() // do not leave half a file behind
                failed++
            }
        }
    }

    // ---- zip / cbz ----

    private fun extractZip(archive: File, sink: Sink, progress: Progress?): Int {
        val (zip, entries) = openZip(archive, Charsets.UTF_8)
            ?: openZip(archive, Charset.forName("CP437")) // names from old Windows tools
            ?: return -1
        zip.use {
            entries.forEachIndexed { i, entry ->
                if (entry.isDirectory) {
                    sink.dir(entry.name, entry.time)
                } else {
                    try {
                        zip.getInputStream(entry).use { sink.file(entry.name, it, entry.time) }
                    } catch (e: Exception) {
                        sink.failed++
                    }
                }
                progress?.update(i + 1, entries.size)
            }
        }
        return sink.failed
    }

    /** Opens the zip and reads every entry name, so a charset error shows up here and not halfway through. */
    private fun openZip(archive: File, charset: Charset): Pair<ZipFile, List<ZipEntry>>? {
        var zip: ZipFile? = null
        return try {
            zip = ZipFile(archive, charset)
            zip to zip.entries().toList()
        } catch (e: IllegalArgumentException) { // "MALFORMED" name on older runtimes
            zip?.close()
            null
        } catch (e: ZipException) { // "bad entry name" on newer runtimes, or a corrupt file
            zip?.close()
            null
        }
    }

    // ---- tar / tar.gz ----

    private fun extractTar(stream: InputStream, sink: Sink, progress: Progress?): Int = stream.use { input ->
        val header = ByteArray(512)
        var longName: String? = null // from a GNU 'L' or pax 'x' record, applies to the next entry
        var done = 0
        try {
            while (readFully(input, header)) {
                if (header.all { it == 0.toByte() }) break // end-of-archive marker
                if (!checksumOk(header)) throw IOException("bad tar header")
                val type = header[156].toInt().toChar()
                val size = number(header, 124, 12)
                val time = number(header, 136, 12) * 1000
                val name = longName ?: headerName(header)
                longName = null
                when (type) {
                    'L' -> { longName = String(readData(input, size, sink.buf), Charsets.UTF_8).trimEnd('\u0000'); continue }
                    'x' -> { longName = paxPath(readData(input, size, sink.buf)); continue }
                    '0', '\u0000', '7' -> if (name.endsWith("/")) {
                        sink.dir(name, time) // pre-POSIX tars mark folders only by the trailing slash
                    } else {
                        val entry = Limited(input, size)
                        sink.file(name, entry, time)
                        skipFully(input, entry.left, sink.buf) // a failed write still has to move past the data
                    }
                    '5' -> sink.dir(name, time)
                    'g' -> skipFully(input, size, sink.buf) // global pax settings: nothing we need
                    else -> { // symlinks, hard links, devices: never created, reported as not extracted
                        skipFully(input, size, sink.buf)
                        sink.failed++
                    }
                }
                skipFully(input, (512 - size % 512) % 512, sink.buf) // data is padded to whole blocks
                progress?.update(++done, 0)
            }
            sink.failed
        } catch (e: IOException) {
            // Truncated or corrupt: keep what was extracted, report the rest as one failure.
            if (done == 0) -1 else sink.failed + 1
        }
    }

    /** "prefix/name" for POSIX ustar; GNU headers use the prefix area for other fields. */
    private fun headerName(h: ByteArray): String {
        val name = text(h, 0, 100)
        val posix = h[257] == 'u'.code.toByte() && h[262] == 0.toByte() // "ustar\0"
        val prefix = if (posix) text(h, 345, 155) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    private fun text(h: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && h[end] != 0.toByte()) end++
        return String(h, off, end - off, Charsets.UTF_8)
    }

    /** Octal field, or GNU base-256 when the high bit is set (files over 8 GB). */
    private fun number(h: ByteArray, off: Int, len: Int): Long {
        if (h[off].toInt() and 0x80 != 0) {
            var v = (h[off].toLong() and 0x7f)
            for (i in off + 1 until off + len) v = (v shl 8) or (h[i].toLong() and 0xff)
            return v
        }
        var v = 0L
        for (i in off until off + len) {
            val c = h[i].toInt().toChar()
            if (c in '0'..'7') v = v * 8 + (c - '0') else if (c != ' ' || v != 0L) break
        }
        return v
    }

    private fun checksumOk(h: ByteArray): Boolean {
        val stored = number(h, 148, 8)
        var unsigned = 0L
        var signed = 0L
        for (i in 0 until 512) {
            val b = if (i in 148..155) ' '.code.toByte() else h[i]
            unsigned += b.toInt() and 0xff
            signed += b
        }
        return stored == unsigned || stored == signed // some old tars summed signed bytes
    }

    /** Pax records are "<len> key=value\n"; only "path" matters to us. */
    private fun paxPath(data: ByteArray): String? {
        var pos = 0
        var path: String? = null
        while (pos < data.size) {
            val space = (pos until data.size).firstOrNull { data[it] == ' '.code.toByte() } ?: break
            val len = String(data, pos, space - pos, Charsets.US_ASCII).toIntOrNull() ?: break
            if (len <= 0 || pos + len > data.size) break
            val record = String(data, space + 1, pos + len - space - 2, Charsets.UTF_8) // drop the "\n"
            if (record.startsWith("path=")) path = record.substring(5)
            pos += len
        }
        return path
    }

    /** Reads a small metadata block (long name / pax); huge ones are not names, so refuse them. */
    private fun readData(input: InputStream, size: Long, buf: ByteArray): ByteArray {
        if (size > 1 shl 20) throw IOException("tar metadata too large")
        val data = ByteArray(size.toInt())
        if (!readFully(input, data)) throw EOFException()
        skipFully(input, (512 - size % 512) % 512, buf)
        return data
    }

    /** False on a clean end of stream before the first byte; throws if the block is cut short. */
    private fun readFully(input: InputStream, into: ByteArray): Boolean {
        var off = 0
        while (off < into.size) {
            val n = input.read(into, off, into.size - off)
            if (n < 0) {
                if (off == 0) return false
                throw EOFException()
            }
            off += n
        }
        return true
    }

    // read() instead of skip(): GZIPInputStream.skip may stop early, and we must land on the next header.
    private fun skipFully(input: InputStream, count: Long, buf: ByteArray) {
        var left = count
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw EOFException()
            left -= n
        }
    }

    /** One tar entry's data: stops at its size and never closes the archive stream. */
    private class Limited(private val input: InputStream, var left: Long) : InputStream() {
        override fun read(): Int {
            if (left <= 0) return -1
            val b = input.read()
            if (b < 0) throw EOFException() else left--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw EOFException()
            left -= n
            return n
        }

        override fun close() {}
    }

    // ---- zip creation ----

    fun zip(sources: List<File>, target: File, progress: Progress? = null): Boolean {
        if (target.exists()) return false // never replace an existing file
        return try {
            val targetPath = target.canonicalPath
            val total = sources.sumOf { countFiles(it) }
            val buf = ByteArray(BUFFER)
            val seen = HashSet<String>()
            var done = 0
            ZipOutputStream(BufferedOutputStream(FileOutputStream(target), BUFFER)).use { out ->
                fun add(file: File, name: String) {
                    if (Files.isSymbolicLink(file.toPath())) return // never follow links
                    if (file.isDirectory) {
                        val children = file.listFiles() ?: throw IOException("cannot list $file")
                        // Explicit folder entries keep empty folders in the zip.
                        if (seen.add("$name/")) {
                            out.putNextEntry(ZipEntry("$name/").apply { time = file.lastModified() })
                            out.closeEntry()
                        }
                        children.sortedBy { it.name }.forEach { add(it, "$name/${it.name}") }
                    } else {
                        // The zip being written may sit inside a source folder; do not zip it into itself.
                        if (file.canonicalPath == targetPath || !seen.add(name)) return
                        out.putNextEntry(ZipEntry(name).apply { time = file.lastModified() })
                        FileInputStream(file).use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        out.closeEntry()
                        progress?.update(++done, total)
                    }
                }
                sources.forEach { add(it, it.name) }
            }
            true
        } catch (e: Exception) {
            target.delete() // no half-written zip left behind
            false
        }
    }

    private fun countFiles(file: File): Int = when {
        Files.isSymbolicLink(file.toPath()) -> 0
        file.isDirectory -> file.listFiles()?.sumOf { countFiles(it) } ?: 0
        else -> 1
    }
}
