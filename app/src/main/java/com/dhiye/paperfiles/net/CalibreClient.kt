package com.dhiye.paperfiles.net

import com.dhiye.paperfiles.fs.FileOps
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.BreakIterator

/**
 * Blocking client for the Calibre content server's JSON API (calibre/srv/ajax.py, content.py,
 * auth.py). No Android classes, so it can be tested on a desktop JVM. Call it off the main thread.
 *
 * [baseUrl] is a normalized address from [parseAddress], e.g. "http://192.168.1.14:8080".
 * Authentication is answered only after the server asks (HTTP 401): Digest (MD5, qop=auth), which
 * Calibre uses without SSL, or Basic when the server asks for that.
 */
class CalibreClient(val baseUrl: String) {

    class Library(val id: String, val name: String)

    class LibraryInfo(val libraries: List<Library>, val defaultId: String?)

    /**
     * One book. [formats] are lower case ("epub"); [sizes] are bytes per format as stored in Calibre.
     * [lastModified] is Calibre's ISO time stamp, "" if missing; it changes whenever the cover does.
     */
    class Book(
        val id: Int,
        val title: String,
        val authors: List<String>,
        val formats: List<String>,
        val sizes: Map<String, Long>,
        val lastModified: String = "",
    ) {
        /** The format a reader most likely wants, or null when the book has no files. */
        val bestFormat: String? get() = CalibreClient.bestFormat(formats)
    }

    /** Sort orders offered to the user; values are Calibre's own field names. */
    enum class Sort(val field: String, val order: String) {
        ADDED("timestamp", "desc"),
        TITLE("title", "asc"),
        AUTHOR("authors,title", "asc"),
    }

    enum class Error {
        UNREACHABLE,    // no connection, timeout, refused
        NOT_CALIBRE,    // answered, but not with Calibre's JSON
        AUTH_REQUIRED,  // 401 and we have no credentials
        AUTH_FAILED,    // 401 again after sending credentials
        FORBIDDEN,      // 403, e.g. banned after too many wrong passwords
        NO_LIBRARIES,
        NOT_FOUND,      // book, format or library is gone
        BAD_SEARCH,     // Calibre could not run the query
        NO_SPACE,
        INTERRUPTED,    // the connection broke during a download
        WRITE_FAILED,
        CANCELLED,
        HTTP,           // any other status; see [CalibreException.status]
    }

    class CalibreException(val error: Error, val status: Int = 0, cause: Throwable? = null) :
        IOException("$error $status", cause)

    @Volatile var username: String? = null
    @Volatile var password: String? = null

    // Digest state, shared by the browsing and the download thread.
    private val authLock = Any()
    private var challenge: Map<String, String>? = null
    private var challengeScheme = ""
    private var nonceCount = 0
    private val random = SecureRandom()

    @Volatile private var downloadConnection: HttpURLConnection? = null

    // ---- API ---------------------------------------------------------------------------------

    fun libraryInfo(): LibraryInfo {
        val json = try {
            getJson("/ajax/library-info")
        } catch (e: CalibreException) {
            // Some other web server (a router page, another app) answers on that port.
            if (e.error == Error.NOT_FOUND || e.error == Error.HTTP) throw CalibreException(Error.NOT_CALIBRE, e.status, e)
            throw e
        }
        val map = json.optJSONObject("library_map") ?: throw CalibreException(Error.NOT_CALIBRE)
        val libs = ArrayList<Library>()
        for (id in map.keys()) libs += Library(id, map.optString(id, id))
        if (libs.isEmpty()) throw CalibreException(Error.NO_LIBRARIES)
        libs.sortBy { it.name.lowercase() }
        return LibraryInfo(libs, json.optString("default_library").ifEmpty { null })
    }

    /** All matching book ids in display order. Ids are small, so even a big library is one short request. */
    fun search(libraryId: String, query: String, sort: Sort): IntArray {
        val path = "/ajax/search/${enc(libraryId)}?num=$MAX_IDS&offset=0&sort=${enc(sort.field)}" +
            "&sort_order=${sort.order}&query=${enc(query)}"
        val json = try {
            getJson(path)
        } catch (e: CalibreException) {
            // A query Calibre cannot parse comes back as 400 or 500 with no useful body.
            if (query.isNotBlank() && e.error == Error.HTTP && (e.status == 400 || e.status == 500)) {
                throw CalibreException(Error.BAD_SEARCH, e.status, e)
            }
            throw e
        }
        val ids = json.optJSONArray("book_ids") ?: throw CalibreException(Error.NOT_CALIBRE)
        return IntArray(ids.length()) { ids.getInt(it) }
    }

    /** Metadata for [ids]; books that vanished or are hidden from this user are left out. */
    fun books(libraryId: String, ids: List<Int>): Map<Int, Book> {
        if (ids.isEmpty()) return emptyMap()
        // category_urls=false: those links cost the server a category scan per book and we never use them.
        val json = getJson("/ajax/books/${enc(libraryId)}?ids=${ids.joinToString(",")}&category_urls=false")
        val out = HashMap<Int, Book>()
        for (key in json.keys()) {
            val b = json.optJSONObject(key) ?: continue
            val id = key.toIntOrNull() ?: continue
            out[id] = parseBook(id, b)
        }
        return out
    }

    /**
     * Streams one format of a book into [dir] as "[fileName].part", then renames it to a free name
     * (never overwriting). [progress] gets (bytes so far, total or -1). [cancelled] is polled between
     * chunks; [abort] unblocks a stalled read. The partial file is always removed on failure.
     */
    fun download(
        libraryId: String,
        bookId: Int,
        format: String,
        dir: File,
        fileName: String,
        cancelled: () -> Boolean,
        progress: (Long, Long) -> Unit,
    ): File {
        if (cancelled()) throw CalibreException(Error.CANCELLED)
        val conn = open("/get/${enc(format)}/$bookId/${enc(libraryId)}", DOWNLOAD_READ_TIMEOUT_MS)
        downloadConnection = conn
        var part: File? = null
        try {
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            if (total > 0 && dir.usableSpace < total + SPACE_MARGIN) throw CalibreException(Error.NO_SPACE)
            val tmp = FileOps.uniqueTarget(dir, "$fileName.part")
            part = tmp
            var done = 0L
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) throw CalibreException(Error.CANCELLED)
                        val n = try {
                            input.read(buf)
                        } catch (e: IOException) {
                            throw CalibreException(if (cancelled()) Error.CANCELLED else Error.INTERRUPTED, cause = e)
                        }
                        if (n < 0) break
                        try {
                            output.write(buf, 0, n)
                        } catch (e: IOException) {
                            val full = dir.usableSpace < SPACE_MARGIN
                            throw CalibreException(if (full) Error.NO_SPACE else Error.WRITE_FAILED, cause = e)
                        }
                        done += n
                        progress(done, total)
                    }
                    try {
                        output.fd.sync() // the reader may be switched off right after "saved"
                    } catch (_: IOException) {
                    }
                }
            }
            if (total >= 0 && done != total) throw CalibreException(Error.INTERRUPTED)
            val target = FileOps.uniqueTarget(dir, fileName)
            if (!tmp.renameTo(target)) throw CalibreException(Error.WRITE_FAILED)
            part = null
            return target
        } catch (e: CalibreException) {
            throw e
        } catch (e: IOException) {
            // Opening the .part file failed: read-only card, folder gone, ...
            throw CalibreException(Error.WRITE_FAILED, cause = e)
        } finally {
            downloadConnection = null
            conn.disconnect()
            part?.delete()
        }
    }

    /**
     * The book's cover as JPEG bytes, scaled by the server to fit [sizePx] x [sizePx]
     * (calibre/srv/content.py, `/get/thumb/{book_id}/{library_id}?sz=WxH`). Null when the book has no
     * cover of its own: Calibre then answers with a cover it draws from the title, which is no use next
     * to the title, or 404 if the book is gone. Null too for anything that is not a small image.
     * Throws [CalibreException] for connection and auth problems. Blocking; call it off the main thread.
     */
    fun cover(libraryId: String, bookId: Int, sizePx: Int): ByteArray? {
        val conn = try {
            open("/get/thumb/$bookId/${enc(libraryId)}?sz=${sizePx}x$sizePx", COVER_READ_TIMEOUT_MS, COVER_CONNECT_TIMEOUT_MS)
        } catch (e: CalibreException) {
            if (e.error == Error.NOT_FOUND) return null
            throw e
        }
        try {
            if (conn.contentType?.startsWith("image/") != true) return null
            if (conn.getHeaderField("Content-Length")?.toLongOrNull()?.let { it > MAX_COVER_BYTES } == true) return null
            val bytes = conn.inputStream.use { readCapped(it, MAX_COVER_BYTES) } ?: return null
            return if (isGeneratedCover(bytes)) null else bytes
        } catch (e: IOException) {
            throw CalibreException(Error.UNREACHABLE, cause = e)
        } finally {
            conn.disconnect()
        }
    }

    /** Breaks a running [download] out of a blocked read. Safe from any thread. */
    fun abort() {
        try {
            downloadConnection?.disconnect()
        } catch (_: Exception) {
        }
    }

    // ---- HTTP --------------------------------------------------------------------------------

    private fun getJson(pathAndQuery: String): JSONObject {
        val conn = open(pathAndQuery, READ_TIMEOUT_MS)
        try {
            val text = conn.inputStream.use { readText(it) }
            return JSONObject(text)
        } catch (e: JSONException) {
            throw CalibreException(Error.NOT_CALIBRE, cause = e)
        } catch (e: IOException) {
            throw CalibreException(Error.UNREACHABLE, cause = e)
        } finally {
            conn.disconnect()
        }
    }

    /** A connected GET with status 200, answering at most one fresh auth challenge on the way. */
    private fun open(pathAndQuery: String, readTimeout: Int, connectTimeout: Int = CONNECT_TIMEOUT_MS): HttpURLConnection {
        var attempts = 0
        while (true) {
            val conn = URL(baseUrl + pathAndQuery).openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeout
            conn.readTimeout = readTimeout
            conn.useCaches = false
            // Without this Android asks for gzip and then hides Content-Length, which progress needs.
            conn.setRequestProperty("Accept-Encoding", "identity")
            val auth = authorization("GET", URI(baseUrl + pathAndQuery).rawPath + rawQuery(pathAndQuery))
            if (auth != null) conn.setRequestProperty("Authorization", auth)
            val status = try {
                conn.responseCode
            } catch (e: IOException) {
                conn.disconnect()
                throw CalibreException(Error.UNREACHABLE, cause = e)
            }
            if (status == HttpURLConnection.HTTP_OK) return conn
            val header = conn.getHeaderField("WWW-Authenticate")
            drain(conn)
            when (status) {
                HttpURLConnection.HTTP_UNAUTHORIZED -> {
                    if (username.isNullOrEmpty()) throw CalibreException(Error.AUTH_REQUIRED, status)
                    // The first 401 may only mean "no or old nonce"; a second one means wrong credentials.
                    if (header == null || attempts >= 1) throw CalibreException(Error.AUTH_FAILED, status)
                    setChallenge(header)
                    attempts++
                }
                HttpURLConnection.HTTP_FORBIDDEN -> throw CalibreException(Error.FORBIDDEN, status)
                HttpURLConnection.HTTP_NOT_FOUND -> throw CalibreException(Error.NOT_FOUND, status)
                else -> throw CalibreException(Error.HTTP, status)
            }
        }
    }

    private fun rawQuery(pathAndQuery: String): String {
        val q = pathAndQuery.indexOf('?')
        return if (q < 0) "" else pathAndQuery.substring(q)
    }

    private fun drain(conn: HttpURLConnection) {
        try {
            conn.errorStream?.use { it.skip(64 * 1024) }
        } catch (_: IOException) {
        }
        conn.disconnect()
    }

    private fun setChallenge(header: String) {
        synchronized(authLock) {
            val space = header.indexOf(' ')
            challengeScheme = (if (space < 0) header else header.substring(0, space)).lowercase()
            challenge = parseParams(if (space < 0) "" else header.substring(space + 1))
            nonceCount = 0
        }
    }

    /** The Authorization header for this request, or null before the server has asked for one. */
    private fun authorization(method: String, uri: String): String? {
        val user = username?.takeIf { it.isNotEmpty() } ?: return null
        val pass = password ?: ""
        synchronized(authLock) {
            val c = challenge ?: return null
            if (challengeScheme == "basic") {
                val raw = "$user:$pass".toByteArray(Charsets.UTF_8)
                return "Basic " + java.util.Base64.getEncoder().encodeToString(raw)
            }
            if (challengeScheme != "digest") return null
            val realm = c["realm"] ?: ""
            val nonce = c["nonce"] ?: return null
            val qops = (c["qop"] ?: "").split(',').map { it.trim().lowercase() }
            val algorithm = c["algorithm"] ?: "MD5"
            val sess = algorithm.equals("MD5-sess", ignoreCase = true)
            val cnonce = hex(ByteArray(8).also { random.nextBytes(it) })
            var ha1 = md5("$user:$realm:$pass")
            if (sess) ha1 = md5("$ha1:$nonce:$cnonce")
            val ha2 = md5("$method:$uri")
            val sb = StringBuilder("Digest ")
            sb.append("username=\"").append(quote(user)).append("\", realm=\"").append(quote(realm))
            sb.append("\", nonce=\"").append(quote(nonce)).append("\", uri=\"").append(quote(uri)).append('"')
            if ("auth" in qops) {
                nonceCount++
                val nc = String.format(java.util.Locale.ROOT, "%08x", nonceCount)
                val response = md5("$ha1:$nonce:$nc:$cnonce:auth:$ha2")
                sb.append(", qop=auth, nc=").append(nc).append(", cnonce=\"").append(cnonce).append('"')
                sb.append(", response=\"").append(response).append('"')
            } else {
                sb.append(", response=\"").append(md5("$ha1:$nonce:$ha2")).append('"')
            }
            sb.append(", algorithm=").append(algorithm)
            c["opaque"]?.let { sb.append(", opaque=\"").append(quote(it)).append('"') }
            return sb.toString()
        }
    }

    private fun parseBook(id: Int, b: JSONObject): Book {
        val authors = ArrayList<String>()
        b.optJSONArray("authors")?.let { a -> for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotBlank() }?.let(authors::add) }
        val formats = ArrayList<String>()
        b.optJSONArray("formats")?.let { f -> for (i in 0 until f.length()) formats += f.optString(i).lowercase() }
        val sizes = HashMap<String, Long>()
        b.optJSONObject("format_metadata")?.let { fm ->
            for (k in fm.keys()) fm.optJSONObject(k)?.optLong("size", -1L)?.takeIf { it >= 0 }?.let { sizes[k.lowercase()] = it }
        }
        return Book(id, b.optString("title").ifBlank { id.toString() }, authors, formats, sizes, b.optString("last_modified"))
    }

    companion object {
        const val DEFAULT_PORT = 8080
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
        private const val MAX_IDS = 1_000_000
        private const val SPACE_MARGIN = 1L shl 20
        // Covers are a nicety: give up sooner than for real work, and never read more than a small image.
        private const val COVER_CONNECT_TIMEOUT_MS = 5_000
        private const val COVER_READ_TIMEOUT_MS = 8_000
        private const val MAX_COVER_BYTES = 1L shl 20

        /** Reader-friendly order; anything not listed comes after, alphabetically. */
        private val FORMAT_PREFERENCE = listOf(
            "epub", "kepub", "azw3", "mobi", "azw", "pdf", "djvu", "cbz", "cbr", "fb2", "docx", "rtf", "txt", "htmlz",
        )

        fun bestFormat(formats: List<String>): String? = sortFormats(formats).firstOrNull()

        fun sortFormats(formats: List<String>): List<String> = formats.sortedWith(
            compareBy<String>({ f ->
                val i = FORMAT_PREFERENCE.indexOf(f.lowercase())
                if (i < 0) FORMAT_PREFERENCE.size else i
            }, { it }),
        )

        /**
         * "192.168.1.14", "192.168.1.14:8080", "http://host:8080/calibre/" -> "http://192.168.1.14:8080",
         * keeping a URL prefix if the server runs under one. Null when it cannot be an address.
         */
        fun parseAddress(input: String): String? {
            var text = input.trim()
            if (text.isEmpty() || text.any { it.isWhitespace() }) return null
            if (!text.contains("://")) text = "http://$text"
            val uri = try {
                URI(text)
            } catch (_: Exception) {
                return null
            }
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host ?: return null
            val port = when {
                uri.port > 0 -> uri.port
                scheme == "https" -> 443
                else -> DEFAULT_PORT
            }
            // The browser address of the web app ends in "#..." or a page path; the API lives at the root.
            val path = (uri.rawPath ?: "").trimEnd('/').removeSuffix("/opds").removeSuffix("/mobile")
            val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
            val defaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            return "$scheme://$hostPart${if (defaultPort) "" else ":$port"}$path"
        }

        /** The address without "http://" for showing and for the text box. */
        fun displayAddress(baseUrl: String): String = baseUrl.removePrefix("http://")

        /**
         * "Title - Author.ext", safe on FAT/exFAT cards (no \ / : * ? " < > | or control characters,
         * no trailing dot or space) and short enough for any file system: names are limited in UTF-8
         * bytes, which matters for Bengali (3 bytes a letter). Non-Latin text is kept as it is.
         */
        fun fileName(title: String, authors: List<String>, format: String): String {
            val ext = format.lowercase().removePrefix("original_").filter { it.isLetterOrDigit() }.ifEmpty { "bin" }
            val author = when {
                authors.isEmpty() -> ""
                authors.size == 1 -> authors[0]
                else -> authors[0] + " & " + authors[1]
            }
            val t = clean(title)
            val a = clean(author).takeIf { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) }
            var base = if (a != null) "$t - $a" else t
            // 255 bytes is the usual limit; leave room for " (12)" and ".part".
            base = truncateUtf8(base, MAX_NAME_BYTES - ext.length - 1).trimEnd(' ', '.', '-').trimEnd()
            if (base.isEmpty()) base = "book"
            return "$base.$ext"
        }

        private const val MAX_NAME_BYTES = 200

        private fun clean(s: String): String {
            val sb = StringBuilder(s.length)
            for (ch in s) {
                when {
                    ch == ':' -> sb.append(" -")
                    ch == '/' || ch == '\\' || ch.isISOControl() -> sb.append(' ')
                    ch == '"' -> sb.append('\'')
                    ch in "*?<>|" -> Unit // dropped: "Why?" reads fine as "Why"
                    else -> sb.append(ch)
                }
            }
            return sb.toString().replace(Regex("\\s+"), " ").replace(" - -", " -").trim().trimEnd('.', ' ')
                .trimStart('.', ' ')
        }

        /** Cuts at a character boundary (never inside a Bengali conjunct or a surrogate pair). */
        private fun truncateUtf8(s: String, maxBytes: Int): String {
            if (s.toByteArray(Charsets.UTF_8).size <= maxBytes) return s
            val it = BreakIterator.getCharacterInstance()
            it.setText(s)
            var end = 0
            var bytes = 0
            var next = it.next()
            while (next != BreakIterator.DONE) {
                val len = s.substring(end, next).toByteArray(Charsets.UTF_8).size
                if (bytes + len > maxBytes) break
                bytes += len
                end = next
                next = it.next()
            }
            return s.substring(0, end)
        }

        /** Percent-encodes everything but RFC 3986 unreserved characters (space becomes %20, not +). */
        fun enc(s: String): String {
            val sb = StringBuilder()
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xff
                val ch = c.toChar()
                if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-._~") sb.append(ch)
                else sb.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
            }
            return sb.toString()
        }

        /** key=value or key="quoted value" pairs separated by commas (RFC 7235 auth-params). */
        internal fun parseParams(s: String): Map<String, String> {
            val out = HashMap<String, String>()
            var i = 0
            while (i < s.length) {
                while (i < s.length && (s[i] == ',' || s[i].isWhitespace())) i++
                val eq = s.indexOf('=', i)
                if (eq < 0) break
                val key = s.substring(i, eq).trim().lowercase()
                i = eq + 1
                val value = StringBuilder()
                if (i < s.length && s[i] == '"') {
                    i++
                    while (i < s.length && s[i] != '"') {
                        if (s[i] == '\\' && i + 1 < s.length) i++
                        value.append(s[i])
                        i++
                    }
                    i++ // closing quote
                } else {
                    while (i < s.length && s[i] != ',') value.append(s[i++])
                }
                out[key] = value.toString().trim()
            }
            return out
        }

        private fun quote(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

        private fun md5(s: String) = hex(MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)))

        private fun hex(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xff
                sb.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 15])
            }
            return sb.toString()
        }

        private fun readText(input: InputStream): String = input.readBytes().toString(Charsets.UTF_8)

        /** All of [input], or null when it is longer than [max] bytes. */
        private fun readCapped(input: InputStream, max: Long): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) return out.toByteArray()
                total += n
                if (total > max) return null
                out.write(buf, 0, n)
            }
        }

        /**
         * True for the cover Calibre draws itself for a book without one: its JPEG carries a comment
         * (COM segment) "Generated cover: calibre x.y.z". Only the header segments before the image
         * data are scanned.
         */
        fun isGeneratedCover(jpeg: ByteArray): Boolean {
            if (jpeg.size < 4 || (jpeg[0].toInt() and 0xff) != 0xFF || (jpeg[1].toInt() and 0xff) != 0xD8) return false
            val tag = "Generated cover".toByteArray(Charsets.US_ASCII)
            var i = 2
            while (i + 4 <= jpeg.size) {
                if ((jpeg[i].toInt() and 0xff) != 0xFF) return false
                val marker = jpeg[i + 1].toInt() and 0xff
                if (marker == 0xFF) { i++; continue } // fill byte
                if (marker == 0xDA || marker == 0xD9) return false // image data starts: no more headers
                val len = ((jpeg[i + 2].toInt() and 0xff) shl 8) or (jpeg[i + 3].toInt() and 0xff)
                if (len < 2) return false
                if (marker == 0xFE && len - 2 >= tag.size && i + 4 + tag.size <= jpeg.size) {
                    if (tag.indices.all { jpeg[i + 4 + it] == tag[it] }) return true
                }
                i += 2 + len
            }
            return false
        }
    }
}
