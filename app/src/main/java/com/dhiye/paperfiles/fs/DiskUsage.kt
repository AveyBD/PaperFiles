package com.dhiye.paperfiles.fs

import java.io.File
import java.nio.file.Files

/**
 * One folder or file in a measured tree. A folder's [children] are its sub-folders plus its
 * [DiskUsage.TOP_FILES] largest files, largest first; the rest of its own files are summed
 * into [otherSize] / [otherCount] so a folder of 20,000 photos does not cost 20,000 objects.
 */
class UsageNode internal constructor(val name: String, val parent: UsageNode?, val isDir: Boolean) {
    /** Bytes of every file below this node (its own length for a file). */
    var size = 0L
        internal set

    /** Number of files below this node (1 for a file). */
    var fileCount = 0
        internal set
    var otherSize = 0L
        internal set
    var otherCount = 0
        internal set
    internal var kids: ArrayList<UsageNode>? = null

    val children: List<UsageNode> get() = kids ?: emptyList()

    /** Absolute path; the root node's name is the volume path. Built on demand to save memory. */
    val path: String
        get() {
            val parts = ArrayList<String>()
            var n: UsageNode? = this
            while (n != null) { // a loop, not recursion: trees can be very deep
                parts += n.name
                n = n.parent
            }
            return parts.asReversed().joinToString("/")
        }

    /** The deepest folder on the way to [target] (an absolute path), or null if outside this tree. */
    fun find(target: String): UsageNode? {
        val rest = when {
            target == path -> return this
            target.startsWith("$path/") -> target.substring(path.length + 1)
            else -> return null
        }
        var node = this
        for (part in rest.split('/')) {
            if (part.isEmpty()) continue
            node = node.children.firstOrNull { it.isDir && it.name == part } ?: break
        }
        return node
    }
}

/** Walks a whole volume once, in the background, and keeps the result for a while. */
object DiskUsage {
    const val TOP_FILES = 50
    private const val CACHE_NANOS = 10 * 60 * 1_000_000_000L

    /** Handed to [measure]; [cancel] may be called from any thread. */
    class Scan {
        @Volatile
        var cancelled = false
            private set

        fun cancel() {
            cancelled = true
        }
    }

    private class Entry(val tree: UsageNode, val time: Long)

    private val cache = HashMap<String, Entry>()

    /**
     * Measures everything below [root]. [progress] gets the number of files counted so far
     * after every folder (callers throttle it). Returns null if [scan] was cancelled.
     *
     * Iterative with an explicit stack, so a very deep tree cannot overflow the thread stack.
     * One listFiles() per folder and only isDirectory + length per entry: on a slow SD card
     * every extra stat call adds up over 50,000 files.
     */
    fun measure(root: File, scan: Scan, progress: (files: Int) -> Unit = {}): UsageNode? {
        val top = UsageNode(root.path, null, true)
        val folders = arrayListOf(top) // every folder, each parent before its children
        val pending = ArrayDeque<Pair<File, UsageNode>>().apply { add(root to top) }
        var counted = 0
        while (pending.isNotEmpty()) {
            if (scan.cancelled) return null
            val (dir, node) = pending.removeLast()
            val entries = dir.listFiles() ?: continue // unreadable (e.g. Android/data): stays empty
            val kids = ArrayList<UsageNode>()
            val files = ArrayList<UsageNode>()
            for (entry in entries) {
                if (entry.isDirectory) {
                    // Only folders can loop, so only they pay for the extra lstat.
                    if (runCatching { Files.isSymbolicLink(entry.toPath()) }.getOrDefault(true)) continue
                    val child = UsageNode(entry.name, node, true)
                    kids += child
                    folders += child
                    pending.add(entry to child)
                } else {
                    val file = UsageNode(entry.name, node, false)
                    file.size = entry.length()
                    file.fileCount = 1
                    files += file
                }
            }
            counted += files.size
            node.fileCount = files.size
            node.size = files.sumOf { it.size }
            if (files.size > TOP_FILES) {
                files.sortByDescending { it.size }
                val rest = files.subList(TOP_FILES, files.size)
                node.otherCount = rest.size
                node.otherSize = rest.sumOf { it.size }
                rest.clear()
            }
            kids += files
            if (kids.isNotEmpty()) node.kids = kids
            progress(counted)
        }
        // Children come after their parent in the list, so walking it backwards finishes every
        // folder's total before it is added to its parent.
        for (i in folders.indices.reversed()) {
            val folder = folders[i]
            folder.kids?.apply { sortByDescending { it.size }; trimToSize() }
            folder.parent?.let { it.size += folder.size; it.fileCount += folder.fileCount }
        }
        return top
    }

    /** A tree measured less than ten minutes ago, so re-opening the screen is instant. */
    @Synchronized
    fun cached(root: String): UsageNode? {
        val entry = cache[root] ?: return null
        if (System.nanoTime() - entry.time < CACHE_NANOS) return entry.tree
        cache.remove(root)
        return null
    }

    @Synchronized
    fun remember(tree: UsageNode) {
        cache[tree.name] = Entry(tree, System.nanoTime())
    }

    @Synchronized
    fun forget(root: String) {
        cache.remove(root)
    }
}
