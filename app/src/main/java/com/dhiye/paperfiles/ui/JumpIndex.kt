package com.dhiye.paperfiles.ui

import com.dhiye.paperfiles.fs.FileItem

/**
 * The arithmetic behind [JumpDialog]: first characters ("initials") and page numbers.
 * No Android classes, so it can be tested on a desktop JVM.
 */
object JumpIndex {

    /** Shared initial for names that start with a digit, a symbol or a combining mark. */
    const val OTHER = "#"

    /** An initial and the index (into the full list) of the item it jumps to. */
    class Entry(val label: String, val index: Int)

    /**
     * The first code point of [name], upper-cased where the script has case, or [OTHER].
     * A code point rather than a grapheme: Bengali "ক্ষ" then files under "ক", like a dictionary.
     */
    fun initialOf(name: String): String {
        if (name.isEmpty()) return OTHER
        val cp = name.codePointAt(0)
        if (!Character.isLetter(cp)) return OTHER
        return String(Character.toChars(Character.toUpperCase(cp)))
    }

    /**
     * Every initial in [items], in list order. Folders always come first, so a letter found in
     * both groups jumps into the larger group: in a folder of thousands of books with a few
     * sub-folders, "M" should land on the M books, not on a folder named "Music".
     */
    fun initials(items: List<FileItem>): List<Entry> {
        val folders = items.count { it.isDir }
        val filesWin = items.size - folders > folders
        val first = LinkedHashMap<String, Int>()
        val inLarger = HashMap<String, Int>()
        items.forEachIndexed { i, item ->
            val key = initialOf(item.name)
            if (key !in first) first[key] = i
            if (item.isDir != filesWin && key !in inLarger) inLarger[key] = i
        }
        return first.map { (key, i) -> Entry(key, inLarger[key] ?: i) }.sortedBy { it.index }
    }

    /** 0-based page that shows item [index]. */
    fun pageOf(index: Int, rowsPerPage: Int): Int = index / rowsPerPage.coerceAtLeast(1)

    /**
     * A typed 1-based page number as a 0-based page, clamped to the list; null if nothing
     * usable was typed. Kotlin's digit parsing accepts Bengali digits (০–৯) as well.
     */
    fun parsePage(text: String, pageCount: Int): Int? =
        text.trim().toLongOrNull()?.let { (it - 1).coerceIn(0L, (pageCount - 1).coerceAtLeast(0).toLong()).toInt() }
}
