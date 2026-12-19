package com.dhiye.paperfiles.net

import com.dhiye.paperfiles.fs.FileOps
import com.dhiye.paperfiles.fs.Sorting
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLConnection
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A tiny HTTP/1.1 server for moving books between a computer and the reader over Wi-Fi.
 *
 * Serves only [root] and what is below it, behind a PIN. Plain JVM code (no android.*) so it can be
 * tested on a desktop. One request per connection; every connection is handled on a small pool of
 * daemon threads and any failure only closes that connection.
 */
class TransferServer(root: File, private val pin: String, private val listener: Listener) {

    interface Listener {
        /** Called on a worker thread after a file has been fully written. [name] is the final name. */
        fun onFileReceived(name: String)
    }

    /** All browser-visible English text, kept together. */
    private object Text {
        const val APP = "PaperFiles"
        const val PIN_PROMPT = "Enter the PIN shown on the reader."
        const val PIN_LABEL = "PIN"
        const val PIN_BUTTON = "Open"
        const val PIN_WRONG = "Wrong PIN. Try again."
        const val PIN_LOCKED = "Too many wrong tries. Wait 30 seconds and try again."
        const val UPLOAD_TITLE = "Send files to this folder"
        const val UPLOAD_DROP = "Drop files here or choose them"
        const val UPLOAD_BUTTON = "Upload"
        const val UPLOAD_DONE = "done"
        const val UPLOAD_FAILED = "failed"
        const val EMPTY = "This folder is empty."
        const val FOLDER = "folder"
    }

    private val root: File = root.canonicalFile
    private val random = SecureRandom()
    private val sessions = LinkedHashSet<String>() // guarded by itself
    private val connections: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val renameLock = Any()
    private val loginLock = Any()
    private var failedLogins = 0 // guarded by loginLock
    private var lockedUntil = 0L // guarded by loginLock

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var stopped = false
    private val pool = ThreadPoolExecutor(
        WORKERS, WORKERS, 30, TimeUnit.SECONDS, ArrayBlockingQueue(QUEUE),
    ) { r -> Thread(r, "transfer-worker").apply { isDaemon = true } }

    val port: Int get() = serverSocket?.localPort ?: -1

    /** Binds to [port] on every interface. Throws an IOException (e.g. BindException) if it is taken. */
    fun start(port: Int) {
        check(serverSocket == null && !stopped) { "already started" }
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port), 16)
        } catch (e: IOException) {
            ss.close()
            throw e
        }
        serverSocket = ss
        Thread({ acceptLoop(ss) }, "transfer-accept").apply { isDaemon = true }.start()
    }

    /** Closes the listening socket and every open connection. Safe to call more than once. */
    fun stop() {
        stopped = true
        try { serverSocket?.close() } catch (_: IOException) {}
        for (s in connections) try { s.close() } catch (_: IOException) {}
        connections.clear()
        pool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!stopped) {
            val socket = try { ss.accept() } catch (_: IOException) { break }
            connections += socket
            try {
                pool.execute { handle(socket) }
            } catch (_: RejectedExecutionException) {
                connections -= socket // busy or stopping: drop rather than queue without bound
                try { socket.close() } catch (_: IOException) {}
            }
        }
    }

    // ---- One connection ----------------------------------------------------------------------

    private class Request(
        val method: String, val path: String, val query: Map<String, String>,
        val headers: Map<String, String>, val input: InputStream,
    ) {
        fun header(name: String) = headers[name]
    }

    /** A complete response; downloads are streamed separately. */
    private class Response(val status: Int, val type: String, val body: ByteArray) {
        val headers = ArrayList<Pair<String, String>>()
        var nonce: String? = null
    }

    private class HttpError(val status: Int) : Exception()

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = HEADER_TIMEOUT_MS // slow or idle clients must not pin a worker
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = BufferedOutputStream(socket.getOutputStream(), BUFFER)
            val response = try {
                val req = readRequest(input)
                socket.soTimeout = BODY_TIMEOUT_MS
                route(req, output) ?: return // null: already streamed
            } catch (e: HttpError) {
                textResponse(e.status, statusText(e.status))
            }
            send(output, response)
        } catch (_: Throwable) {
            // Malformed request, client went away, disk full... only this connection is affected.
        } finally {
            connections -= socket
            try { socket.close() } catch (_: IOException) {}
        }
    }

    private fun readRequest(input: InputStream): Request {
        val line = readLine(input, MAX_REQUEST_LINE) ?: throw HttpError(400)
        val parts = line.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw HttpError(400)
        val headers = HashMap<String, String>()
        var total = 0
        while (true) {
            val h = readLine(input, MAX_HEADERS) ?: throw HttpError(400)
            if (h.isEmpty()) break
            total += h.length
            if (total > MAX_HEADERS || headers.size >= MAX_HEADER_COUNT) throw HttpError(431)
            val colon = h.indexOf(':')
            if (colon <= 0) throw HttpError(400)
            val name = h.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = h.substring(colon + 1).trim()
            // Two different lengths is a request-smuggling trick; refuse.
            if (name == "content-length" && headers[name].let { it != null && it != value }) throw HttpError(400)
            headers[name] = headers[name]?.let { if (name == "cookie") "$it; $value" else it } ?: value
        }
        val target = parts[1]
        if (!target.startsWith("/")) throw HttpError(400)
        val q = target.indexOf('?')
        val path = if (q < 0) target else target.substring(0, q)
        val query = if (q < 0) emptyMap() else parseForm(target.substring(q + 1))
        return Request(parts[0], path, query, headers, input)
    }

    /** Reads one CRLF (or LF) terminated line as ISO-8859-1; null at end of stream. */
    private fun readLine(input: InputStream, max: Int): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else throw HttpError(400)
            if (b == '\n'.code) break
            if (sb.length >= max) throw HttpError(if (max == MAX_REQUEST_LINE) 414 else 431)
            sb.append(b.toChar())
        }
        if (sb.endsWith("\r")) sb.setLength(sb.length - 1)
        return sb.toString()
    }

    private fun parseForm(s: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (pair in s.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq < 0) pair else pair.substring(0, eq)
            val v = if (eq < 0) "" else pair.substring(eq + 1)
            try {
                map.putIfAbsent(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"))
            } catch (_: IllegalArgumentException) {
                throw HttpError(400) // broken %-escape
            }
        }
        return map
    }

    private fun route(req: Request, out: OutputStream): Response? {
        if (req.method != "GET" && req.method != "POST") {
            return textResponse(405, statusText(405)).apply { headers += "Allow" to "GET, POST" }
        }
        checkHost(req)
        val post = req.method == "POST"
        if (post) {
            checkSameOrigin(req)
            // We only read bodies with a known length; chunked uploads are not needed by browsers.
            if (req.header("transfer-encoding") != null) throw HttpError(411)
        }
        val authed = isAuthed(req)
        return when {
            req.path == "/login" && post -> login(req)
            req.path == "/" && !post -> if (authed) listing(req) else loginPage(200, null)
            !authed -> {
                drain(req)
                if (wantsJson(req)) json(401, false, "Not signed in", emptyList()) else textResponse(401, statusText(401))
            }
            req.path == "/dl" && !post -> { download(req, out); null }
            req.path == "/up" && post -> upload(req)
            else -> textResponse(404, statusText(404))
        }
    }

    /**
     * Only accept requests addressed to an IP literal (what the reader shows) or localhost. This
     * defeats DNS rebinding, where a web page on some other site re-points its own name at us.
     */
    private fun checkHost(req: Request) {
        val host = req.header("host") ?: throw HttpError(400)
        if (host.startsWith("[")) return // IPv6 literal
        val name = host.substringBefore(':')
        if (name != "localhost" && !IPV4.matches(name)) throw HttpError(403)
    }

    /** Cross-site POSTs are refused even though the cookie is SameSite=Strict (defence in depth). */
    private fun checkSameOrigin(req: Request) {
        if (req.header("sec-fetch-site").let { it != null && it != "same-origin" && it != "none" }) {
            throw HttpError(403)
        }
        val origin = req.header("origin") ?: return
        val host = req.header("host") ?: throw HttpError(403)
        if (origin != "http://$host") throw HttpError(403)
    }

    // ---- Auth --------------------------------------------------------------------------------

    private fun isAuthed(req: Request): Boolean {
        val cookies = req.header("cookie") ?: return false
        val token = cookies.split(';').map { it.trim() }
            .firstOrNull { it.startsWith("$COOKIE=") }?.substring(COOKIE.length + 1) ?: return false
        val bytes = token.toByteArray()
        // Compare against every session in full so timing says nothing about the token.
        synchronized(sessions) {
            var ok = false
            for (s in sessions) ok = ok or MessageDigest.isEqual(s.toByteArray(), bytes)
            return ok
        }
    }

    private fun login(req: Request): Response {
        val length = contentLength(req)
        if (length > 1024) throw HttpError(413)
        val body = String(readFully(req.input, length.toInt()), Charsets.UTF_8)
        val given = parseForm(body)["pin"].orEmpty()
        synchronized(loginLock) {
            val now = System.currentTimeMillis()
            if (now < lockedUntil) return loginPage(429, Text.PIN_LOCKED)
            if (!MessageDigest.isEqual(given.toByteArray(), pin.toByteArray())) {
                if (++failedLogins >= MAX_FAILED_LOGINS) {
                    failedLogins = 0
                    lockedUntil = now + LOCKOUT_MS
                    return loginPage(429, Text.PIN_LOCKED)
                }
                return loginPage(403, Text.PIN_WRONG)
            }
            failedLogins = 0
        }
        val token = randomHex(16) // 128 bits
        synchronized(sessions) {
            sessions += token
            if (sessions.size > MAX_SESSIONS) sessions.remove(sessions.first())
        }
        return redirect("/").apply {
            headers += "Set-Cookie" to "$COOKIE=$token; Path=/; HttpOnly; SameSite=Strict"
        }
    }

    // ---- Paths -------------------------------------------------------------------------------

    /**
     * Turns a client path relative to the root into a file, or throws 403. Refuses absolute paths,
     * "." / ".." segments, hidden segments, backslashes and anything whose canonical path (after
     * resolving symlinks) leaves the root.
     */
    private fun resolve(rel: String?): File {
        val r = rel.orEmpty()
        if (r.startsWith("/") || r.contains('\\') || r.contains('\u0000')) throw HttpError(403)
        var f = root
        for (seg in r.split('/')) {
            if (seg.isEmpty()) continue
            if (seg == "." || seg == ".." || seg.startsWith(".")) throw HttpError(403)
            f = File(f, seg)
        }
        if (!FileOps.isInside(f, root)) throw HttpError(403)
        return f
    }

    private fun relative(f: File): String = f.path.removePrefix(root.path).trimStart('/')

    /** Visible children: no hidden files, no symlinks that point out of the root. */
    private fun children(dir: File): List<File> =
        (dir.listFiles() ?: emptyArray()).filter { c ->
            !c.name.startsWith(".") && (!Files.isSymbolicLink(c.toPath()) || FileOps.isInside(c, root))
        }

    // ---- Pages -------------------------------------------------------------------------------

    private fun listing(req: Request): Response {
        val dir = resolve(req.query["p"])
        if (!dir.isDirectory) return textResponse(404, statusText(404))
        val nonce = randomHex(16)
        val rel = relative(dir)
        val entries = children(dir).sortedWith { a, b ->
            val ad = a.isDirectory
            if (ad != b.isDirectory) (if (ad) -1 else 1) else Sorting.naturalCompare(a.name, b.name)
        }
        val h = StringBuilder(4096)
        h.append(head(nonce, root.name.ifEmpty { Text.APP }))
        // Breadcrumb: root name, then one link per folder level.
        h.append("<nav>")
        h.append("<a href=\"/\">").append(esc(root.name.ifEmpty { "/" })).append("</a>")
        var acc = ""
        for (seg in rel.split('/').filter { it.isNotEmpty() }) {
            acc = if (acc.isEmpty()) seg else "$acc/$seg"
            h.append(" / <a href=\"/?p=").append(esc(enc(acc))).append("\">").append(esc(seg)).append("</a>")
        }
        h.append("</nav>")
        val action = "/up?p=" + enc(rel)
        h.append("<form id=\"up\" method=\"post\" enctype=\"multipart/form-data\" action=\"")
            .append(esc(action)).append("\"><h2>").append(Text.UPLOAD_TITLE).append("</h2>")
            .append("<label id=\"drop\">").append(Text.UPLOAD_DROP)
            .append("<input id=\"files\" type=\"file\" name=\"file\" multiple></label>")
            .append("<button type=\"submit\">").append(Text.UPLOAD_BUTTON).append("</button>")
            .append("<ul id=\"progress\"></ul></form>")
        h.append("<table>")
        if (entries.isEmpty()) h.append("<tr><td>").append(Text.EMPTY).append("</td></tr>")
        for (f in entries) {
            val p = esc(enc(if (rel.isEmpty()) f.name else "$rel/${f.name}"))
            if (f.isDirectory) {
                h.append("<tr><td><a class=\"dir\" href=\"/?p=").append(p).append("\">").append(esc(f.name))
                    .append("/</a></td><td>").append(Text.FOLDER).append("</td></tr>")
            } else {
                h.append("<tr><td><a href=\"/dl?p=").append(p).append("\">").append(esc(f.name))
                    .append("</a></td><td>").append(formatSize(f.length())).append("</td></tr>")
            }
        }
        h.append("</table>")
        h.append("<script nonce=\"").append(nonce).append("\">").append(SCRIPT).append("</script></body></html>")
        return html(200, h.toString(), nonce)
    }

    private fun loginPage(status: Int, message: String?): Response {
        val nonce = randomHex(16)
        val h = StringBuilder(head(nonce, Text.APP))
        h.append("<form class=\"login\" method=\"post\" action=\"/login\"><h2>").append(Text.PIN_PROMPT).append("</h2>")
        if (message != null) h.append("<p class=\"err\">").append(message).append("</p>")
        h.append("<label>").append(Text.PIN_LABEL)
            .append(" <input name=\"pin\" inputmode=\"numeric\" autocomplete=\"off\" maxlength=\"8\" autofocus></label>")
            .append("<button type=\"submit\">").append(Text.PIN_BUTTON).append("</button></form></body></html>")
        return html(status, h.toString(), nonce)
    }

    private fun head(nonce: String, title: String) =
        "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>${esc(title)}</title><style nonce=\"$nonce\">$STYLE</style></head><body>" +
            "<h1>${Text.APP}</h1>"

    // ---- Download ----------------------------------------------------------------------------

    private fun download(req: Request, out: OutputStream) {
        val f = resolve(req.query["p"])
        if (!f.isFile) throw HttpError(404)
        FileInputStream(f).use { input ->
            val length = f.length()
            val type = URLConnection.guessContentTypeFromName(f.name) ?: "application/octet-stream"
            val r = Response(200, type, ByteArray(0))
            r.headers += "Content-Disposition" to contentDisposition(f.name)
            writeHead(out, r, length)
            val buf = ByteArray(BUFFER)
            var left = length
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break // file shrank under us; the client sees a short body
                out.write(buf, 0, n)
                left -= n
            }
            out.flush()
        }
    }

    /** RFC 6266 / 5987: an ASCII fallback plus the exact UTF-8 name, so Bengali names survive. */
    private fun contentDisposition(name: String): String {
        val ascii = name.map { if (it.code in 0x20..0x7e && it != '"' && it != '\\') it else '_' }.joinToString("")
        val sb = StringBuilder()
        for (b in name.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in "!#$&+-.^_`|~")) sb.append(c.toChar())
            else sb.append('%').append(HEX[c shr 4]).append(HEX[c and 15])
        }
        return "attachment; filename=\"$ascii\"; filename*=UTF-8''$sb"
    }

    // ---- Upload ------------------------------------------------------------------------------

    private fun upload(req: Request): Response {
        val ajax = wantsJson(req)
        val dir = resolve(req.query["p"])
        if (!dir.isDirectory) throw HttpError(404)
        val length = contentLength(req)
        val type = req.header("content-type").orEmpty()
        val boundary = Regex("boundary=(?:\"([^\"]{1,70})\"|([^;\\s]{1,70}))", RegexOption.IGNORE_CASE)
            .find(type)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
        if (!type.startsWith("multipart/form-data", ignoreCase = true) || boundary == null) throw HttpError(400)
        if (length > dir.usableSpace) {
            drain(req)
            return if (ajax) json(507, false, "Not enough space", emptyList()) else textResponse(507, statusText(507))
        }
        val body = LimitedInputStream(req.input, length)
        val reader = MultipartReader(body, boundary)
        val saved = ArrayList<String>()
        if (!reader.skipPreamble()) throw HttpError(400)
        while (reader.nextPart()) {
            val headers = reader.readPartHeaders() ?: throw HttpError(400)
            val disposition = headers["content-disposition"].orEmpty()
            val name = fileNameOf(disposition)
            if (name == null) {
                reader.copyBody(null) // an ordinary form field (or an empty file input): skip it
                continue
            }
            val target = receive(reader, dir, name) ?: break
            saved += target.name
            listener.onFileReceived(target.name)
        }
        // Read the epilogue too: closing a socket with unread input makes the client see a reset.
        if (reader.finished) try { body.skip(DRAIN_LIMIT) } catch (_: IOException) {}
        if (!reader.finished) {
            return if (ajax) json(400, false, "Upload incomplete", saved) else textResponse(400, statusText(400))
        }
        return if (ajax) json(200, true, null, saved) else redirect("/?p=" + enc(relative(dir)))
    }

    /** Streams one part into a hidden ".part" file, then renames it without ever overwriting. */
    private fun receive(reader: MultipartReader, dir: File, name: String): File? {
        val tmp = File(dir, ".upload-" + randomHex(8) + ".part")
        var ok = false
        try {
            FileOutputStream(tmp).use { out -> ok = reader.copyBody(out) }
            if (!ok) return null
            synchronized(renameLock) {
                while (true) {
                    val target = FileOps.uniqueTarget(dir, name)
                    try {
                        // No REPLACE_EXISTING: fails instead of overwriting if someone else won the race.
                        Files.move(tmp.toPath(), target.toPath())
                        return target
                    } catch (_: FileAlreadyExistsException) {
                        continue
                    }
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete() // failed or interrupted: no half files left behind
        }
    }

    /** The client's file name reduced to a safe single name, or null if this part is not a file. */
    private fun fileNameOf(disposition: String): String? {
        val m = Regex("filename=\"((?:[^\"\\\\]|\\\\.)*)\"|filename=([^;\\s]+)").find(disposition) ?: return null
        var n = m.groupValues[1].ifEmpty { m.groupValues[2] }.replace("\\\"", "\"").replace("%22", "\"")
        n = n.substringAfterLast('/').substringAfterLast('\\') // browsers on Windows used to send full paths
        n = n.filter { it >= ' ' && it != '\u007f' }.trim().trimStart('.')
        if (n.isEmpty() || !FileOps.isValidName(n) || n.toByteArray().size > 255) return null
        return n
    }

    // ---- Response helpers --------------------------------------------------------------------

    private fun contentLength(req: Request): Long =
        req.header("content-length")?.toLongOrNull()?.takeIf { it >= 0 } ?: throw HttpError(411)

    /** Reads (and discards) a small unread body so the client sees our reply instead of a reset. */
    private fun drain(req: Request) {
        val n = req.header("content-length")?.toLongOrNull() ?: return
        if (n > DRAIN_LIMIT) return
        try { LimitedInputStream(req.input, n).skip(n) } catch (_: IOException) {}
    }

    private fun wantsJson(req: Request) =
        req.query["ajax"] == "1" || req.header("accept").orEmpty().startsWith("application/json")

    private fun html(status: Int, body: String, nonce: String) =
        Response(status, "text/html; charset=utf-8", body.toByteArray(Charsets.UTF_8)).apply { this.nonce = nonce }

    private fun textResponse(status: Int, text: String) =
        Response(status, "text/plain; charset=utf-8", "$status $text\n".toByteArray(Charsets.UTF_8))

    private fun redirect(location: String) =
        Response(303, "text/plain; charset=utf-8", ByteArray(0)).apply { headers += "Location" to location }

    private fun json(status: Int, ok: Boolean, error: String?, files: List<String>): Response {
        val sb = StringBuilder("{\"ok\":").append(ok)
        if (error != null) sb.append(",\"error\":\"").append(jsonEsc(error)).append('"')
        sb.append(",\"files\":[").append(files.joinToString(",") { "\"" + jsonEsc(it) + "\"" }).append("]}")
        return Response(status, "application/json; charset=utf-8", sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun send(out: OutputStream, r: Response) {
        writeHead(out, r, r.body.size.toLong())
        out.write(r.body)
        out.flush()
    }

    private fun writeHead(out: OutputStream, r: Response, length: Long) {
        val csp = r.nonce?.let {
            "default-src 'none'; style-src 'nonce-$it'; script-src 'nonce-$it'; connect-src 'self'; " +
                "form-action 'self'; base-uri 'none'; frame-ancestors 'none'"
        } ?: "default-src 'none'; frame-ancestors 'none'"
        val sb = StringBuilder("HTTP/1.1 ").append(r.status).append(' ').append(statusText(r.status)).append("\r\n")
        sb.append("Content-Type: ").append(r.type).append("\r\nContent-Length: ").append(length)
            .append("\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff")
            .append("\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\nContent-Security-Policy: ")
            .append(csp).append("\r\n")
        for ((k, v) in r.headers) sb.append(k).append(": ").append(v.replace("\r", "").replace("\n", "")).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        val sb = StringBuilder(bytes * 2)
        for (x in b) sb.append(HEX[(x.toInt() shr 4) and 15]).append(HEX[x.toInt() and 15])
        return sb.toString()
    }

    // ---- Multipart -----------------------------------------------------------------------------

    /**
     * Streaming multipart/form-data reader. The body is scanned for "\r\nboundary" with a fixed
     * buffer; only the last delimiter-length bytes are ever held back, so a boundary split across
     * two reads is still found and memory use does not depend on the file size.
     */
    private class MultipartReader(private val input: InputStream, boundary: String) {
        // A virtual leading CRLF lets the first delimiter look like all the others.
        private val delim = ("\r\n--" + boundary).toByteArray(Charsets.ISO_8859_1)
        private val buf = ByteArray(BUFFER + delim.size)
        private var start = 0
        private var end = 2
        private var eof = false
        var finished = false
            private set

        init { buf[0] = '\r'.code.toByte(); buf[1] = '\n'.code.toByte() }

        /** Ensures at least [n] unread bytes are buffered; false if the stream ends first. */
        private fun fill(n: Int): Boolean {
            while (end - start < n) {
                if (eof) return false
                if (start > 0) { System.arraycopy(buf, start, buf, 0, end - start); end -= start; start = 0 }
                val r = input.read(buf, end, buf.size - end)
                if (r < 0) eof = true else end += r
            }
            return true
        }

        private fun indexOfDelim(): Int {
            val first = delim[0]
            var i = start
            val last = end - delim.size
            outer@ while (i <= last) {
                if (buf[i] != first) { i++; continue }
                for (k in 1 until delim.size) if (buf[i + k] != delim[k]) { i++; continue@outer }
                return i
            }
            return -1
        }

        /** Copies bytes up to the next delimiter into [out] (or discards them). True if one was found. */
        fun copyBody(out: OutputStream?): Boolean {
            while (true) {
                val at = indexOfDelim()
                if (at >= 0) {
                    out?.write(buf, start, at - start)
                    start = at + delim.size
                    return true
                }
                // Everything except a possible delimiter prefix at the very end is file content.
                val safe = maxOf(start, end - delim.size + 1)
                out?.write(buf, start, safe - start)
                start = safe
                if (eof) return false
                val before = end - start
                fill(before + 1)
            }
        }

        fun skipPreamble(): Boolean = copyBody(null)

        /** After a delimiter: "--" ends the body, CRLF starts another part. */
        fun nextPart(): Boolean {
            if (!fill(2)) return false
            val a = buf[start].toInt().toChar()
            val b = buf[start + 1].toInt().toChar()
            start += 2
            if (a == '-' && b == '-') { finished = true; return false }
            return a == '\r' && b == '\n'
        }

        /** Part headers as lower-case names; UTF-8 because browsers send raw UTF-8 file names. */
        fun readPartHeaders(): Map<String, String>? {
            val map = HashMap<String, String>()
            var total = 0
            while (true) {
                val line = ByteArrayOutputStream()
                while (true) {
                    if (!fill(1)) return null
                    val c = buf[start++]
                    if (c == '\n'.code.toByte()) break
                    line.write(c.toInt())
                    if (++total > MAX_HEADERS) return null
                }
                val s = line.toString("UTF-8").removeSuffix("\r")
                if (s.isEmpty()) return map
                val colon = s.indexOf(':')
                if (colon > 0) map[s.substring(0, colon).trim().lowercase(Locale.ROOT)] = s.substring(colon + 1).trim()
            }
        }
    }

    /** Never reads past the declared Content-Length, so a client cannot make us wait for more. */
    private class LimitedInputStream(private val input: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int {
            if (left <= 0) return -1
            val b = input.read()
            if (b >= 0) left-- else left = 0
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) { left = 0; return -1 }
            left -= n
            return n
        }
    }

    companion object {
        private const val WORKERS = 6
        private const val QUEUE = 16
        private const val BUFFER = 64 * 1024
        private const val HEADER_TIMEOUT_MS = 15_000
        private const val BODY_TIMEOUT_MS = 60_000
        private const val MAX_REQUEST_LINE = 8 * 1024
        private const val MAX_HEADERS = 16 * 1024
        private const val MAX_HEADER_COUNT = 64
        private const val MAX_FAILED_LOGINS = 5
        private const val LOCKOUT_MS = 30_000L
        private const val MAX_SESSIONS = 32
        private const val DRAIN_LIMIT = 256 * 1024L
        private const val COOKIE = "pf_session"
        private const val HEX = "0123456789abcdef"
        private val IPV4 = Regex("\\d{1,3}(\\.\\d{1,3}){3}")

        /** A fresh 4-digit PIN. */
        fun newPin(): String = String.format(Locale.ROOT, "%04d", SecureRandom().nextInt(10_000))

        private fun statusText(code: Int) = when (code) {
            200 -> "OK"; 303 -> "See Other"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
            404 -> "Not Found"; 405 -> "Method Not Allowed"; 411 -> "Length Required"; 413 -> "Payload Too Large"
            414 -> "URI Too Long"; 429 -> "Too Many Requests"; 431 -> "Request Header Fields Too Large"
            507 -> "Insufficient Storage"; else -> "Error"
        }

        private fun readFully(input: InputStream, n: Int): ByteArray {
            val b = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(b, off, n - off)
                if (r < 0) throw SocketException("short body")
                off += r
            }
            return b
        }

        /** Escapes text for HTML element content and double- or single-quoted attributes. */
        private fun esc(s: String): String {
            val sb = StringBuilder(s.length + 16)
            for (c in s) when (c) {
                '&' -> sb.append("&amp;"); '<' -> sb.append("&lt;"); '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;"); '\'' -> sb.append("&#39;"); else -> sb.append(c)
            }
            return sb.toString()
        }

        /** URL-encodes a relative path for a query value; slashes stay readable. */
        private fun enc(path: String) = URLEncoder.encode(path, "UTF-8").replace("+", "%20").replace("%2F", "/")

        private fun jsonEsc(s: String): String {
            val sb = StringBuilder()
            for (c in s) when {
                c == '"' -> sb.append("\\\""); c == '\\' -> sb.append("\\\\")
                c < ' ' || c == '<' || c == '>' -> sb.append(String.format(Locale.ROOT, "\\u%04x", c.code))
                else -> sb.append(c)
            }
            return sb.toString()
        }

        private fun formatSize(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val units = arrayOf("KB", "MB", "GB", "TB")
            var v = bytes / 1024.0
            var i = 0
            while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
            return String.format(Locale.ROOT, if (v < 10) "%.1f %s" else "%.0f %s", v, units[i])
        }

        private const val STYLE = """
:root{color-scheme:light dark;--fg:#111;--bg:#fff;--line:#ccc;--accent:#0b57d0}
@media(prefers-color-scheme:dark){:root{--fg:#eee;--bg:#161616;--line:#444;--accent:#8ab4f8}}
body{font:16px/1.5 system-ui,sans-serif;color:var(--fg);background:var(--bg);max-width:52rem;margin:0 auto;padding:1rem}
h1{font-size:1.3rem;margin:0 0 .5rem}h2{font-size:1.05rem;margin:0 0 .5rem}
a{color:var(--accent);text-decoration:none}a:hover{text-decoration:underline}
nav{margin-bottom:1rem;word-break:break-all}
form{border:1px solid var(--line);border-radius:8px;padding:1rem;margin-bottom:1rem}
#drop{display:block;border:2px dashed var(--line);border-radius:8px;padding:1.5rem;text-align:center;cursor:pointer}
#drop.over{border-color:var(--accent)}#drop input{display:block;margin:.75rem auto 0}
button{font:inherit;margin-top:.75rem;padding:.4rem 1.2rem;border-radius:6px;border:1px solid var(--line);background:var(--bg);color:var(--fg);cursor:pointer}
input[name=pin]{font:inherit;font-size:1.4rem;width:6em;letter-spacing:.2em;padding:.2rem .4rem}
.err{color:#c5221f}#progress{list-style:none;padding:0;margin:.5rem 0 0}#progress li{word-break:break-all}
progress{width:8rem;margin-inline-start:.5rem;vertical-align:middle}
table{width:100%;border-collapse:collapse}td{padding:.45rem .25rem;border-bottom:1px solid var(--line);word-break:break-word}
td:last-child{text-align:end;white-space:nowrap;width:7rem}a.dir{font-weight:600}
"""

        // Uploads selected or dropped files one by one with per-file progress, then reloads the
        // listing. Without JS the form still posts normally and the server redirects back.
        private const val SCRIPT = """
(function(){var f=document.getElementById('up'),inp=document.getElementById('files'),
drop=document.getElementById('drop'),list=document.getElementById('progress');
function send(files){var i=0,action=f.getAttribute('action')+'&ajax=1';
function next(){if(i>=files.length){location.reload();return}var file=files[i++];
var li=document.createElement('li'),bar=document.createElement('progress'),st=document.createElement('span');
li.textContent=file.name;bar.max=100;bar.value=0;li.appendChild(bar);li.appendChild(st);list.appendChild(li);
var x=new XMLHttpRequest();x.open('POST',action);
x.upload.onprogress=function(e){if(e.lengthComputable)bar.value=Math.floor(e.loaded*100/e.total)};
x.onload=function(){st.textContent=' '+(x.status==200?'""" + Text.UPLOAD_DONE + """':'""" + Text.UPLOAD_FAILED +
            """ ('+x.status+')');next()};
x.onerror=function(){st.textContent=' """ + Text.UPLOAD_FAILED + """';next()};
var d=new FormData();d.append('file',file,file.name);x.send(d)}next()}
f.addEventListener('submit',function(e){if(!inp.files.length){e.preventDefault();return}e.preventDefault();send(inp.files)});
['dragenter','dragover'].forEach(function(t){drop.addEventListener(t,function(e){e.preventDefault();drop.classList.add('over')})});
['dragleave','drop'].forEach(function(t){drop.addEventListener(t,function(e){e.preventDefault();drop.classList.remove('over')})});
drop.addEventListener('drop',function(e){if(e.dataTransfer.files.length)send(e.dataTransfer.files)});})();
"""
    }
}
