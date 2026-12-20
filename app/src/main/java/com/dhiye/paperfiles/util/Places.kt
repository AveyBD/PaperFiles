package com.dhiye.paperfiles.util

import android.content.Context

/**
 * Bookmarked paths and recently opened files, each kept in order in its own preferences file.
 *
 * Reads and writes are cheap enough for the main thread (SharedPreferences stays in memory after
 * the first load and `apply()` writes in the background). Nothing here touches the file system:
 * whether a path still exists is for the caller to check on its background thread, and missing
 * entries are kept, because a removed SD card may come back.
 */
class Places(context: Context) {
    private val sp = context.getSharedPreferences("places", Context.MODE_PRIVATE)

    /** Bookmarks in the order they were added (oldest first). */
    fun bookmarks(): List<String> = read(KEY_BOOKMARKS)

    fun isBookmarked(path: String): Boolean = PlaceLists.clean(path) in bookmarks()

    fun addBookmark(path: String) = write(KEY_BOOKMARKS, PlaceLists.append(bookmarks(), path))

    fun removeBookmark(path: String) = write(KEY_BOOKMARKS, PlaceLists.remove(bookmarks(), path))

    /** Recently opened files, newest first. */
    fun recents(): List<String> = read(KEY_RECENTS)

    /** Puts [path] at the front of the recent list (moving it if already there). */
    fun addRecent(path: String) = write(KEY_RECENTS, PlaceLists.pushFront(recents(), path, MAX_RECENTS))

    fun removeRecent(path: String) = write(KEY_RECENTS, PlaceLists.remove(recents(), path))

    fun clearRecents() = write(KEY_RECENTS, emptyList())

    /** [old] was renamed or moved to [new]; entries at or under it follow. */
    fun pathMoved(old: String, new: String) {
        update { PlaceLists.moved(it, old, new) }
    }

    /** [path] was deleted from PaperFiles; entries at or under it are dropped. */
    fun pathGone(path: String) {
        update { PlaceLists.gone(it, path) }
    }

    private fun update(change: (List<String>) -> List<String>) {
        val b = bookmarks()
        val r = recents()
        val nb = change(b)
        val nr = change(r)
        if (nb == b && nr == r) return
        sp.edit()
            .putString(KEY_BOOKMARKS, PlaceLists.encode(nb))
            .putString(KEY_RECENTS, PlaceLists.encode(nr))
            .apply()
    }

    private fun read(key: String): List<String> = PlaceLists.decode(sp.getString(key, null))

    private fun write(key: String, paths: List<String>) {
        sp.edit().putString(key, PlaceLists.encode(paths)).apply()
    }

    companion object {
        const val MAX_RECENTS = 30
        private const val KEY_BOOKMARKS = "bookmarks"
        private const val KEY_RECENTS = "recents"
    }
}

/**
 * The list logic of [Places] as pure functions (lists in, lists out), so it can be tested on a
 * desktop JVM. Paths are absolute; a trailing slash is ignored.
 */
object PlaceLists {

    /**
     * Length-prefixed encoding, "<length>:<path>" repeated. Paths may hold any character,
     * newlines and commas included, so no separator character would be safe. Lengths count
     * UTF-16 units, the same on both ends.
     */
    fun encode(paths: List<String>): String {
        val sb = StringBuilder()
        for (p in paths) sb.append(p.length).append(':').append(p)
        return sb.toString()
    }

    /** The inverse of [encode]; stops at the first damaged entry and keeps what came before. */
    fun decode(text: String?): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            val colon = text.indexOf(':', i)
            if (colon < 0) break
            val len = text.substring(i, colon).toIntOrNull() ?: break
            val end = colon + 1 + len
            if (len < 0 || end > text.length) break
            out += text.substring(colon + 1, end)
            i = end
        }
        return out
    }

    /** "/a/b/" -> "/a/b"; the root "/" stays as it is. */
    fun clean(path: String): String = if (path.length > 1) path.trimEnd('/').ifEmpty { "/" } else path

    /** True when [path] is [dir] itself or lies somewhere inside it. */
    fun isUnder(path: String, dir: String): Boolean =
        path == dir || dir == "/" || path.startsWith("$dir/")

    /** Adds [path] at the end unless it is already there. */
    fun append(list: List<String>, path: String): List<String> {
        val p = clean(path)
        return if (p in list) list else list + p
    }

    /** Puts [path] first, drops its older copy and keeps at most [cap] entries. */
    fun pushFront(list: List<String>, path: String, cap: Int): List<String> {
        val p = clean(path)
        val out = ArrayList<String>(list.size + 1)
        out += p
        for (q in list) if (q != p) out += q
        return if (out.size > cap) out.subList(0, cap).toList() else out
    }

    fun remove(list: List<String>, path: String): List<String> {
        val p = clean(path)
        return list.filter { it != p }
    }

    /** Rewrites [old] and everything under it to live under [new]; a duplicate keeps its first place. */
    fun moved(list: List<String>, old: String, new: String): List<String> {
        val o = clean(old)
        val n = clean(new)
        if (o == n) return list
        return list.map { p ->
            when {
                p == o -> n
                isUnder(p, o) -> if (o == "/") n.trimEnd('/') + p else n + p.substring(o.length)
                else -> p
            }
        }.distinct()
    }

    /** Drops [path] and everything under it. */
    fun gone(list: List<String>, path: String): List<String> {
        val g = clean(path)
        return list.filter { !isUnder(it, g) }
    }
}
