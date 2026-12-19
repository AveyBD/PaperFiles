package com.dhiye.paperfiles.fs

enum class SortBy { NAME, DATE, SIZE, TYPE }

object Sorting {

    /** Folders always come first; [reverse] flips only the order inside each group. */
    fun comparator(by: SortBy, reverse: Boolean): Comparator<FileItem> {
        val key: Comparator<FileItem> = when (by) {
            SortBy.NAME -> Comparator { a, b -> naturalCompare(a.name, b.name) }
            SortBy.DATE -> Comparator { a, b -> b.modified.compareTo(a.modified) }
            SortBy.SIZE -> Comparator { a, b -> b.size.compareTo(a.size) }
            SortBy.TYPE -> Comparator { a, b -> a.ext.compareTo(b.ext) }
        }
        return Comparator { a, b ->
            if (a.isDir != b.isDir) return@Comparator if (a.isDir) -1 else 1
            var r = key.compare(a, b)
            if (reverse) r = -r
            if (r != 0) r else naturalCompare(a.name, b.name)
        }
    }

    /**
     * Case-insensitive compare where digit runs are compared as numbers,
     * so "Chapter 2" sorts before "Chapter 10". Allocation free.
     */
    fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        val la = a.length
        val lb = b.length
        while (i < la && j < lb) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isAsciiDigit() && cb.isAsciiDigit()) {
                while (i < la && a[i] == '0') i++
                while (j < lb && b[j] == '0') j++
                val si = i
                val sj = j
                while (i < la && a[i].isAsciiDigit()) i++
                while (j < lb && b[j].isAsciiDigit()) j++
                val lenDiff = (i - si) - (j - sj)
                if (lenDiff != 0) return lenDiff
                var k = 0
                while (si + k < i) {
                    val d = a[si + k] - b[sj + k]
                    if (d != 0) return d
                    k++
                }
            } else {
                val d = ca.lowercaseChar() - cb.lowercaseChar()
                if (d != 0) return d
                i++
                j++
            }
        }
        val rest = (la - i) - (lb - j)
        return if (rest != 0) rest else a.compareTo(b)
    }

    private fun Char.isAsciiDigit() = this in '0'..'9'
}
