package com.dhiye.paperfiles.fs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Optional cover thumbnails for books, comics and pictures, prepared for a 16-level grey panel.
 *
 * - [cached] is a memory lookup only and is safe on the main thread.
 * - [load] works through a batch on one low-priority background thread and calls back once.
 * - Results (and failures, as empty files) are kept on disk in cacheDir/thumbs, so a folder is
 *   parsed once and every later visit costs one PNG decode per row.
 *
 * Bitmaps are ARGB_8888: a 44dp slot on a 300 ppi screen is about 120 px, so one cover is at
 * most ~58 KB and the 48-entry memory cache stays under ~3 MB. RGB_565 would halve that but it
 * cannot hold the 16 grey levels exactly (5/6-bit channels), which shifts the dithered levels.
 */
class Thumbnails(context: Context) {

    private val dir = File(context.cacheDir, "thumbs")
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger()
    private val memory = LruCache<String, Bitmap>(MEMORY_ENTRIES)
    /** Keys known to have no thumbnail (broken file, no cover); touched on both threads. */
    private val failed: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    private var writesSinceTrim = TRIM_EVERY // trim once early in the first batch

    // One worker thread; it exits after a short idle time so an abandoned instance leaks nothing.
    private val worker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "thumbnails").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    fun supports(item: FileItem): Boolean = !item.isDir && item.ext in SUPPORTED

    /** Memory hit or null. Never touches the disk. */
    fun cached(item: FileItem, sizePx: Int): Bitmap? =
        if (!supports(item)) null else memory.get(key(item.file.absolutePath, item.modified, item.size, sizePx))

    /** True when [load] would have something to do for [item]: not in memory and not a known failure. */
    fun needsLoad(item: FileItem, sizePx: Int): Boolean {
        if (!supports(item)) return false
        val k = key(item.file.absolutePath, item.modified, item.size, sizePx)
        return memory.get(k) == null && k !in failed
    }

    /**
     * Produces thumbnails for [items] on the worker, then calls [onDone] once on the main thread.
     * A newer call cancels the rest of this batch and its callback.
     */
    fun load(items: List<FileItem>, sizePx: Int, onDone: () -> Unit) {
        val gen = generation.incrementAndGet()
        // Snapshot on the calling thread: FileItem's lazy stat values are not thread-safe.
        val jobs = items.filter { supports(it) }.map {
            Job(it.file, it.ext, key(it.file.absolutePath, it.modified, it.size, sizePx))
        }
        try {
            worker.execute {
                for (job in jobs) {
                    if (generation.get() != gen) return@execute
                    try {
                        produce(job, sizePx)
                    } catch (t: Throwable) { // includes OutOfMemoryError on a huge page
                        failed.add(job.key)
                    }
                }
                try {
                    maybeTrim()
                } catch (_: Throwable) {
                }
                main.post { if (generation.get() == gen) onDone() }
            }
        } catch (_: Exception) {
            // Executor already shut down: nothing to do.
        }
    }

    fun shutdown() {
        generation.incrementAndGet()
        worker.shutdownNow()
    }

    private class Job(val file: File, val ext: String, val key: String)

    // ---- worker side -------------------------------------------------------------------------

    private fun produce(job: Job, sizePx: Int) {
        if (memory.get(job.key) != null || job.key in failed) return
        val cacheFile = File(dir, sha1(job.key) + ".png")
        if (cacheFile.exists()) {
            if (cacheFile.length() == 0L) {
                failed.add(job.key)
                return
            }
            val bmp = BitmapFactory.decodeFile(cacheFile.path)
            if (bmp != null) {
                cacheFile.setLastModified(System.currentTimeMillis()) // keeps the trim LRU-ish
                memory.put(job.key, bmp)
                return
            }
            cacheFile.delete() // unreadable: build it again
        }
        val bmp = try {
            render(job, sizePx)
        } catch (t: Throwable) {
            null
        }
        dir.mkdirs()
        if (bmp == null) {
            failed.add(job.key)
            try { cacheFile.createNewFile() } catch (_: Exception) { }
        } else {
            memory.put(job.key, bmp)
            try {
                FileOutputStream(cacheFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } catch (_: Exception) {
                cacheFile.delete()
            }
        }
        writesSinceTrim++
    }

    private fun render(job: Job, sizePx: Int): Bitmap? {
        val source = when (job.ext) {
            "pdf" -> renderPdf(job.file, sizePx)
            "epub" -> ZipFile(job.file).use { zip ->
                val container = readEntry(zip, "META-INF/container.xml")?.let { String(it, Charsets.UTF_8) } ?: return null
                val opfPath = CoverFinder.opfPath(container) ?: return null
                val opf = readEntry(zip, opfPath)?.let { String(it, Charsets.UTF_8) } ?: return null
                val cover = CoverFinder.coverPath(opf, opfPath) ?: return null
                readEntry(zip, cover)?.let { decodeBytes(it, sizePx) }
            }
            "cbz" -> ZipFile(job.file).use { zip ->
                val first = zip.entries().asSequence()
                    .filter { !it.isDirectory && CoverFinder.isImagePath(it.name) && !it.name.startsWith("__MACOSX/") }
                    .minWithOrNull { a, b -> Sorting.naturalCompare(a.name, b.name) } ?: return null
                readEntry(zip, first.name)?.let { decodeBytes(it, sizePx) }
            }
            else -> decodeFile(job.file, sizePx)
        } ?: return null
        return toEink(source, sizePx)
    }

    private fun renderPdf(file: File, sizePx: Int): Bitmap? {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount < 1) return null
                renderer.openPage(0).use { page ->
                    val pw = max(1, page.width)
                    val ph = max(1, page.height)
                    val scale = min(sizePx.toFloat() / pw, sizePx.toFloat() / ph)
                    val w = max(1, (pw * scale).roundToInt())
                    val h = max(1, (ph * scale).roundToInt())
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE) // PDF pages are transparent where nothing is painted
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return bmp
                }
            }
        }
    }

    private fun decodeFile(file: File, sizePx: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = sampleSize(opts.outWidth, opts.outHeight, sizePx)
        val bmp = BitmapFactory.decodeFile(file.path, opts) ?: return null
        return if (file.extension.equals("jpg", true) || file.extension.equals("jpeg", true)) {
            rotateByExif(file, bmp)
        } else bmp
    }

    private fun decodeBytes(bytes: ByteArray, sizePx: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        opts.inJustDecodeBounds = false
        opts.inSampleSize = sampleSize(opts.outWidth, opts.outHeight, sizePx)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    /** Largest power of two that keeps the longer side at least [sizePx]. */
    private fun sampleSize(w: Int, h: Int, sizePx: Int): Int {
        var s = 1
        while (max(w, h) / (s * 2) >= sizePx) s *= 2
        return s
    }

    private fun rotateByExif(file: File, bmp: Bitmap): Bitmap {
        val degrees = try {
            when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (_: Exception) {
            0f
        }
        if (degrees == 0f) return bmp
        val m = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    /** Fits [src] into sizePx x sizePx (no crop), flattens it on white, greys and dithers it. */
    private fun toEink(src: Bitmap, sizePx: Int): Bitmap {
        val scale = min(1f, min(sizePx.toFloat() / src.width, sizePx.toFloat() / src.height))
        val w = max(1, (src.width * scale).roundToInt())
        val h = max(1, (src.height * scale).roundToInt())
        val scaled = if (w == src.width && h == src.height) src else Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        scaled.getPixels(px, 0, w, 0, 0, w, h)
        EinkDither.process(px, w, h)
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun readEntry(zip: ZipFile, path: String): ByteArray? {
        val entry = zip.getEntry(path)
            ?: zip.entries().asSequence().firstOrNull { it.name.equals(path, ignoreCase = true) }
            ?: return null
        if (entry.size > MAX_ENTRY_BYTES) return null
        return zip.getInputStream(entry).use { readCapped(it) }
    }

    /** Reads at most [MAX_ENTRY_BYTES]; a lying zip header cannot make us inflate more. */
    private fun readCapped(input: InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_ENTRY_BYTES) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun maybeTrim() {
        if (writesSinceTrim < TRIM_EVERY) return
        writesSinceTrim = 0
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK_BYTES) return
        files.sortBy { it.lastModified() }
        for (f in files) {
            if (total <= MAX_DISK_BYTES * 3 / 4) break // trim to 75% so this does not run every batch
            total -= f.length()
            f.delete()
        }
    }

    private fun key(path: String, modified: Long, length: Long, sizePx: Int) = "$path|$modified|$length|$sizePx"

    private fun sha1(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0xf])
        }
        return sb.toString()
    }

    private companion object {
        val SUPPORTED = setOf("epub", "pdf", "cbz", "jpg", "jpeg", "png", "webp", "gif", "bmp")
        const val MEMORY_ENTRIES = 48
        const val MAX_ENTRY_BYTES = 20L * 1024 * 1024
        const val MAX_DISK_BYTES = 20L * 1024 * 1024
        const val TRIM_EVERY = 64
        const val HEX = "0123456789abcdef"
    }
}

// ---- Pure logic below: no android.* so it can be checked on a plain JVM. --------------------
// PURE-START

/** Finds an EPUB's cover image path inside the zip. Tolerant scanner, not a full XML parser. */
internal object CoverFinder {

    private val TAG = Regex("<\\s*([A-Za-z_][\\w.:-]*)([^>]*)>")
    private val ATTR = Regex("([A-Za-z_][\\w.:-]*)\\s*=\\s*(\"([^\"]*)\"|'([^']*)')")
    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")

    private class Tag(val name: String, val attrs: Map<String, String>)

    /** Tags in document order; names and attribute names lower-cased and without namespace prefix. */
    private fun tags(xml: String): List<Tag> {
        val text = xml.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        return TAG.findAll(text).map { m ->
            val attrs = HashMap<String, String>()
            for (a in ATTR.findAll(m.groupValues[2])) {
                val value = a.groups[3]?.value ?: a.groups[4]?.value ?: ""
                attrs[localName(a.groupValues[1])] = unescape(value)
            }
            Tag(localName(m.groupValues[1]), attrs)
        }.toList()
    }

    private fun localName(n: String) = n.substringAfterLast(':').lowercase()

    private fun unescape(s: String): String {
        if ('&' !in s) return s
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&")
    }

    /** META-INF/container.xml -> path of the OPF (package document) inside the zip. */
    fun opfPath(containerXml: String): String? =
        tags(containerXml).firstOrNull { it.name == "rootfile" && !it.attrs["full-path"].isNullOrBlank() }
            ?.attrs?.get("full-path")?.trim()?.removePrefix("/")

    fun isImagePath(path: String): Boolean = path.substringAfterLast('.', "").lowercase() in IMAGE_EXT

    /** The cover image's path inside the zip, resolved against the OPF's folder; null if none. */
    fun coverPath(opfXml: String, opfPath: String): String? {
        val all = tags(opfXml)
        val items = all.filter { it.name == "item" && !it.attrs["href"].isNullOrBlank() }
        fun isImage(t: Tag): Boolean {
            val mt = t.attrs["media-type"]
            return if (mt != null) mt.trim().lowercase().startsWith("image/") else isImagePath(hrefOf(t))
        }

        // 1. EPUB 3: <item properties="cover-image">
        var cover = items.firstOrNull { t ->
            t.attrs["properties"]?.split(' ', '\t', '\n')?.any { it == "cover-image" } == true
        }
        // 2. EPUB 2: <meta name="cover" content="item-id"> (some books put the href there instead)
        if (cover == null) {
            val id = all.firstOrNull { it.name == "meta" && it.attrs["name"]?.trim()?.lowercase() == "cover" }
                ?.attrs?.get("content")?.trim()
            if (!id.isNullOrEmpty()) {
                cover = items.firstOrNull { it.attrs["id"] == id && isImage(it) }
                    ?: items.firstOrNull { hrefOf(it) == id && isImage(it) }
            }
        }
        // 3. An image whose id or href mentions "cover".
        if (cover == null) {
            cover = items.firstOrNull { t ->
                isImage(t) && ((t.attrs["id"] ?: "").contains("cover", true) || hrefOf(t).contains("cover", true))
            }
        }
        // 4. The first image in the manifest.
        if (cover == null) cover = items.firstOrNull { isImage(it) }
        return cover?.let { resolve(opfPath, percentDecode(hrefOf(it))) }
    }

    private fun hrefOf(t: Tag) = (t.attrs["href"] ?: "").trim().substringBefore('#')

    /** Resolves [href] relative to the folder of [basePath]; handles "." and "..". */
    fun resolve(basePath: String, href: String): String {
        if (href.startsWith("/")) return normalize(href.removePrefix("/"))
        val baseDir = basePath.substringBeforeLast('/', "")
        return normalize(if (baseDir.isEmpty()) href else "$baseDir/$href")
    }

    private fun normalize(path: String): String {
        val out = ArrayList<String>()
        for (part in path.split('/')) {
            when (part) {
                "", "." -> {}
                ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                else -> out.add(part)
            }
        }
        return out.joinToString("/")
    }

    /** %XX decoding as UTF-8. Unlike URLDecoder, '+' stays a plus (it is legal in file names). */
    fun percentDecode(s: String): String {
        if ('%' !in s) return s
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length &&
                s[i + 1].digitToIntOrNull(16) != null && s[i + 2].digitToIntOrNull(16) != null
            ) {
                bytes.write(s.substring(i + 1, i + 3).toInt(16))
                i += 3
            } else {
                // Copy the whole run up to the next '%' so surrogate pairs stay together.
                var end = s.indexOf('%', i + 1)
                if (end < 0) end = s.length
                bytes.write(s.substring(i, end).toByteArray(Charsets.UTF_8))
                i = end
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }
}

/** Greyscale, mild contrast stretch, 16 levels with Floyd–Steinberg dithering. */
internal object EinkDither {

    /** [px] holds ARGB pixels of a [w] x [h] image; it is rewritten in place as opaque grey. */
    fun process(px: IntArray, w: Int, h: Int) {
        val n = w * h
        if (n == 0) return
        val hist = IntArray(256)
        for (i in 0 until n) {
            val c = px[i]
            val a = c ushr 24
            var r = (c shr 16) and 0xff
            var g = (c shr 8) and 0xff
            var b = c and 0xff
            if (a < 255) { // flatten transparent images onto the white page
                r = (r * a + 255 * (255 - a)) / 255
                g = (g * a + 255 * (255 - a)) / 255
                b = (b * a + 255 * (255 - a)) / 255
            }
            val y = (r * 299 + g * 587 + b * 114) / 1000
            px[i] = y
            hist[y]++
        }

        // Mild stretch: map the 1st..99th percentile to full range, but never stretch harder
        // than black at 32 and white at 223 (gain 1.33), so washed-out art gains contrast without clipping.
        val cut = n / 100
        var lo = 0
        var acc = 0
        while (lo < 255 && acc + hist[lo] <= cut) { acc += hist[lo]; lo++ }
        var hi = 255
        acc = 0
        while (hi > 0 && acc + hist[hi] <= cut) { acc += hist[hi]; hi-- }
        lo = min(lo, 32)
        hi = max(hi, 223)
        val range = hi - lo

        // Error diffusion in 1/16 units; two row buffers with one pixel of padding at each end.
        var cur = IntArray(w + 2)
        var next = IntArray(w + 2)
        for (yRow in 0 until h) {
            java.util.Arrays.fill(next, 0)
            val base = yRow * w
            for (x in 0 until w) {
                val stretched = ((px[base + x] - lo) * 255 + range / 2) / range
                val v = (stretched * 16 + cur[x + 1]).coerceIn(0, 255 * 16)
                val level = (v * 15 + 255 * 8) / (255 * 16) // nearest of 16 levels
                val q = level * 17
                val err = v - q * 16
                cur[x + 2] += err * 7 / 16
                next[x] += err * 3 / 16
                next[x + 1] += err * 5 / 16
                next[x + 2] += err / 16
                px[base + x] = (0xff shl 24) or (q shl 16) or (q shl 8) or q
            }
            val t = cur; cur = next; next = t
        }
    }
}
// PURE-END
