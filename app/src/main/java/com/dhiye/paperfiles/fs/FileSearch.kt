package com.dhiye.paperfiles.fs

import java.io.File
import java.nio.file.Files
import java.text.Normalizer

/**
 * Finds files and folders under one folder whose names contain every word of a query.
 *
 * The walk is iterative and breadth first, so when the result cap is hit the matches nearest the
 * top of the tree are the ones kept. Symbolic links to folders are listed (they can match) but
 * never entered, which keeps the walk inside the tree and makes loops impossible.
 * No Android classes: tested on a desktop JVM.
 */
object FileSearch {

    /** More than anyone pages through on e-ink; past this the user should type more words. */
    const val LIMIT = 2000

    class Hit(val file: File, val isDir: Boolean) {
        val name: String get() = file.name
    }

    /** [capped]: the walk stopped at the limit, so there may be more matches. */
    class Result(val hits: List<Hit>, val capped: Boolean, val folders: Int)

    /** Shared with the worker thread; [cancel] makes the walk stop at its next entry. */
    class Scan {
        @Volatile
        var cancelled = false
            private set

        fun cancel() {
            cancelled = true
        }
    }

    /** Folders first, then natural name order; equal names (common for books) by folder. */
    val ORDER: Comparator<Hit> = Comparator { a, b ->
        if (a.isDir != b.isDir) return@Comparator if (a.isDir) -1 else 1
        val r = Sorting.naturalCompare(a.name, b.name)
        if (r != 0) r else Sorting.naturalCompare(a.file.path, b.file.path)
    }

    /** The query's words, folded like names. Empty when there is nothing to search for. */
    fun terms(query: String): List<String> {
        val words = ArrayList<String>()
        val sb = StringBuilder()
        for (c in fold(query)) {
            if (c.isWhitespace()) { // Kotlin's isWhitespace includes no-break spaces
                if (sb.isNotEmpty()) words += sb.toString()
                sb.setLength(0)
            } else {
                sb.append(c)
            }
        }
        if (sb.isNotEmpty()) words += sb.toString()
        return words.distinct()
    }

    fun matches(name: String, terms: List<String>): Boolean {
        if (terms.isEmpty()) return false
        val folded = fold(name)
        for (t in terms) if (!folded.contains(t)) return false
        return true
    }

    /**
     * Canonical form for comparing: NFC, lower case, without zero-width joiners. Keyboards differ
     * in whether they put ZWJ/ZWNJ into Bengali conjuncts, and file names come from everywhere.
     */
    fun fold(s: String): String {
        var ascii = true
        for (c in s) if (c.code >= 0x80) { ascii = false; break }
        if (ascii) return s.lowercase()
        val nfc = Normalizer.normalize(s, Normalizer.Form.NFC)
        val sb = StringBuilder(nfc.length)
        for (c in nfc) if (c !in ZERO_WIDTH) sb.append(c)
        return sb.toString().lowercase()
    }

    private const val ZERO_WIDTH = "\u200B\u200C\u200D\uFEFF"

    /**
     * Blocking: run on a background thread. [onBatch] is called on that thread with the new
     * matches of each folder that had any. Returns null if [scan] was cancelled.
     */
    fun search(
        root: File,
        query: String,
        showHidden: Boolean,
        scan: Scan,
        limit: Int = LIMIT,
        onBatch: (List<Hit>) -> Unit = {},
    ): Result? {
        val terms = terms(query)
        val hits = ArrayList<Hit>()
        if (terms.isEmpty()) return Result(hits, false, 0)
        val queue = ArrayDeque<File>()
        queue.addLast(root) // the root itself may be a link (/sdcard): it is always entered
        var folders = 0
        var capped = false
        walk@ while (queue.isNotEmpty()) {
            if (scan.cancelled) return null
            val dir = queue.removeFirst()
            val entries = dir.listFiles() ?: continue // unreadable: skipped
            folders++
            var batch: ArrayList<Hit>? = null
            for (entry in entries) {
                if (scan.cancelled) return null
                val name = entry.name
                if (!showHidden && name.startsWith('.')) continue
                val isDir = entry.isDirectory
                if (isDir && !isLink(entry)) queue.addLast(entry)
                if (matches(name, terms)) {
                    val hit = Hit(entry, isDir)
                    hits += hit
                    (batch ?: ArrayList<Hit>().also { batch = it }) += hit
                    if (hits.size >= limit) {
                        capped = true
                        batch?.let(onBatch)
                        break@walk
                    }
                }
            }
            batch?.let(onBatch)
        }
        hits.sortWith(ORDER)
        return Result(hits, capped, folders)
    }

    private fun isLink(f: File) = runCatching { Files.isSymbolicLink(f.toPath()) }.getOrDefault(true)
}
