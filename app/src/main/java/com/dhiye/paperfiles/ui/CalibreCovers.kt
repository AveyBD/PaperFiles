package com.dhiye.paperfiles.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.LruCache
import com.dhiye.paperfiles.fs.EinkDither
import com.dhiye.paperfiles.net.CalibreClient
import com.dhiye.paperfiles.net.CalibreClient.CalibreException
import com.dhiye.paperfiles.net.CalibreClient.Error
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Cover thumbnails for the Calibre library list, prepared like the file list's ([EinkDither]).
 *
 * - [cached] is a memory lookup, safe on the main thread.
 * - [load] fetches one page of covers on its own low-priority thread and calls back once, so a page
 *   costs at most one extra refresh. A newer [load] (or [cancel]) drops the rest of the batch.
 * - Dithered covers are kept as PNGs in cacheDir/calibre-covers, keyed by server, library, book and
 *   the book's last_modified (Calibre bumps it when the cover changes), so revisiting needs no network.
 *   "No cover of its own" is kept there too, as an empty file. Other failures are only remembered
 *   until [forgetMisses] or the screen closes.
 *
 * Its own thread, not the screen's browse or download executor: a batch is up to a page of requests,
 * each allowed several seconds, and queued on the browse thread it would hold up the next page turn;
 * on the download thread it would wait behind a long download and then hold up the next one.
 */
class CalibreCovers(context: Context) {

    class Job(val key: String, val libraryId: String, val bookId: Int)

    private val dir = File(context.cacheDir, "calibre-covers")
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger()
    private val memory = LruCache<String, Bitmap>(MEMORY_ENTRIES)
    private val missed: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    private var writesSinceTrim = TRIM_EVERY // trim once early in the first batch

    private val worker = ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "calibre-covers").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    fun cached(key: String): Bitmap? = memory.get(key)

    fun needsLoad(key: String): Boolean = memory.get(key) == null && key !in missed

    /** Drops a running batch and its callback. */
    fun cancel() {
        generation.incrementAndGet()
    }

    /** Lets books that failed (timeouts, server errors) be tried again. */
    fun forgetMisses() = missed.clear()

    /** Fetches [jobs] in order on the cover thread, then calls [onDone] once on the main thread. */
    fun load(client: CalibreClient, jobs: List<Job>, sizePx: Int, onDone: () -> Unit) {
        val gen = generation.incrementAndGet()
        if (jobs.isEmpty()) return
        try {
            worker.execute {
                for (job in jobs) {
                    if (generation.get() != gen) return@execute
                    try {
                        produce(client, job, sizePx)
                    } catch (e: CalibreException) {
                        // Server gone, or it wants a password: the rest of the page would fail the same
                        // way, one timeout each. Stop here and remember nothing, so a later page tries again.
                        if (e.error == Error.UNREACHABLE || e.error == Error.AUTH_REQUIRED ||
                            e.error == Error.AUTH_FAILED || e.error == Error.FORBIDDEN
                        ) break
                        missed.add(job.key)
                    } catch (t: Throwable) { // includes OutOfMemoryError
                        missed.add(job.key)
                    }
                }
                try {
                    maybeTrim()
                } catch (_: Throwable) {
                }
                main.post { if (generation.get() == gen) onDone() }
            }
        } catch (_: Exception) {
            // Executor already shut down.
        }
    }

    fun shutdown() {
        generation.incrementAndGet()
        worker.shutdownNow()
    }

    // ---- cover thread ------------------------------------------------------------------------

    private fun produce(client: CalibreClient, job: Job, sizePx: Int) {
        if (memory.get(job.key) != null || job.key in missed) return
        val file = File(dir, sha1(job.key) + ".png")
        if (file.exists()) {
            if (file.length() == 0L) {
                missed.add(job.key)
                return
            }
            val bmp = BitmapFactory.decodeFile(file.path)
            if (bmp != null) {
                file.setLastModified(System.currentTimeMillis()) // keeps the trim LRU-ish
                memory.put(job.key, bmp)
                return
            }
            file.delete()
        }
        val bytes = client.cover(job.libraryId, job.bookId, sizePx)
        val bmp = bytes?.let { toEink(it, sizePx) }
        dir.mkdirs()
        if (bmp == null) {
            missed.add(job.key)
            // Only "no cover of its own" is worth keeping; an image we could not decode may be fixed later.
            if (bytes == null) try { file.createNewFile() } catch (_: Exception) { }
        } else {
            memory.put(job.key, bmp)
            try {
                FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } catch (_: Exception) {
                file.delete()
            }
        }
        writesSinceTrim++
    }

    /** Decodes, fits into sizePx x sizePx (the server already scaled it; this only guards), dithers. */
    private fun toEink(bytes: ByteArray, sizePx: Int): Bitmap? {
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val scale = min(1f, min(sizePx.toFloat() / src.width, sizePx.toFloat() / src.height))
        val w = max(1, (src.width * scale).roundToInt())
        val h = max(1, (src.height * scale).roundToInt())
        val scaled = if (w == src.width && h == src.height) src else Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        scaled.getPixels(px, 0, w, 0, 0, w, h)
        EinkDither.process(px, w, h)
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun maybeTrim() {
        if (writesSinceTrim < TRIM_EVERY) return
        writesSinceTrim = 0
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK_BYTES) return
        files.sortBy { it.lastModified() }
        for (f in files) {
            if (total <= MAX_DISK_BYTES * 3 / 4) break
            total -= f.length()
            f.delete()
        }
    }

    private fun sha1(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0xf])
        }
        return sb.toString()
    }

    companion object {
        private const val MEMORY_ENTRIES = 48
        private const val MAX_DISK_BYTES = 5L * 1024 * 1024
        private const val TRIM_EVERY = 64
        private const val HEX = "0123456789abcdef"

        fun key(baseUrl: String, libraryId: String, book: CalibreClient.Book, sizePx: Int) =
            "$baseUrl|$libraryId|${book.id}|${book.lastModified}|$sizePx"
    }
}
