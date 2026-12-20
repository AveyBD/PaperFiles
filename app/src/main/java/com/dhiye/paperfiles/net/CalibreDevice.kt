package com.dhiye.paperfiles.net

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Makes the reader a calibre "wireless device": the client side of calibre's smart device app
 * protocol (calibre/devices/smart_device_app/driver.py), the one calibre drives when the user
 * starts a wireless device connection.
 *
 * calibre leads the conversation. Every message, both ways, is `<decimal byte length>[opcode, {args}]`;
 * book contents travel as raw bytes right after a SEND_BOOK / GET_BOOK_FILE_SEGMENT message.
 *
 * Books are written under [root] only. What this class has put there is remembered in a small
 * JSON index in [indexDir] (the app's private files, never the user's folder), and only those
 * files are ever replaced, deleted or sent back to calibre.
 *
 * Plain JVM code (no android.*; org.json is part of the platform) so it can be tested on a desktop
 * against calibre's real driver. Single use: [start] once, [stop] once. Listener calls come from
 * the worker thread.
 */
class CalibreDevice(
    private val root: File,
    indexDir: File,
    /** Shown in calibre, e.g. "PaperFiles (Boox Page)". */
    private val deviceName: String,
    /** The reader model, e.g. "Page". */
    private val deviceModel: String,
    private val listener: Listener,
    /** Formats the reader opens, most preferred first: calibre converts to the first one it can. */
    private val extensions: List<String> = DEFAULT_EXTENSIONS,
) {

    enum class State {
        /** Broadcasting for calibre (or trying the manual address); backs off between tries. */
        SEARCHING,
        /** No network interface that can broadcast, and no manual address. */
        NO_NETWORK,
        CONNECTING,
        /** Connected and idle. */
        CONNECTED,
        /** A book is arriving: see [Status.title], [Status.book], [Status.books]. */
        RECEIVING,
        /** calibre wants a password and none is set. Waits for [retry]. */
        PASSWORD_NEEDED,
        /** calibre refused the password. Waits for [retry]. */
        PASSWORD_WRONG,
        /** calibre is talking to another device; tries again after a pause. */
        BUSY,
        /** calibre disconnected the reader on purpose. Waits for [retry]. */
        EJECTED,
        /** calibre kept closing the connection before the handshake. Waits for [retry]. */
        FAILED,
    }

    /**
     * [host] is the computer's name (from discovery) or the address; [library] the calibre library
     * name once connected. [book] is 1-based.
     */
    class Status(
        val state: State,
        val host: String = "",
        val library: String = "",
        val title: String = "",
        val book: Int = 0,
        val books: Int = 0,
    )

    enum class Problem { NO_SPACE, WRITE_FAILED, BAD_NAME }

    interface Listener {
        fun onStatus(status: Status)
        /** A book was written to [file]. */
        fun onBookReceived(file: File, title: String)
        /** calibre deleted [file] (which this class had put there). */
        fun onBookDeleted(file: File)
        fun onProblem(problem: Problem, title: String)
        /** A message calibre asked the device to show (already in calibre's language). */
        fun onCalibreMessage(text: String)
    }

    companion object {
        const val DEFAULT_PORT = 9090
        /** calibre answers a UDP datagram on the first of these it could bind. */
        val BROADCAST_PORTS = intArrayOf(54982, 48123, 39001, 44044, 59678)
        val DEFAULT_EXTENSIONS = listOf(
            "epub", "kepub", "azw3", "mobi", "azw", "prc", "pdf", "djvu", "fb2", "fbz",
            "cbz", "cbr", "docx", "doc", "rtf", "txt", "chm", "html", "htm",
        )

        private const val APP_NAME = "PaperFiles"
        private const val PROTOCOL_VERSION = 1
        private const val PACKET_LEN = 16 * 1024
        private const val COVER_HEIGHT = 64 // we do not keep covers; a small one costs less to send
        private const val CONNECT_TIMEOUT_MS = 5_000
        /** calibre sends a NOOP every few seconds while connected; silence this long means it is gone. */
        private const val READ_TIMEOUT_MS = 120_000
        private const val DISCOVERY_WAIT_MS = 2_000
        private val SEARCH_BACKOFF_MS = longArrayOf(3_000, 5_000, 10_000, 20_000, 30_000, 60_000)
        private const val BUSY_WAIT_MS = 30_000L
        /** calibre locks a peer out after 5 failed opens (until it restarts), so stop well before. */
        private const val MAX_EARLY_CLOSES = 3
        private const val MAX_MESSAGE = 32 * 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 150
        private const val MAX_DEPTH = 4
        private const val SPACE_MARGIN = 1024 * 1024L
        /** One transfer at a time, so one fixed name; a leftover from a crash is removed on start. */
        const val TEMP_NAME = ".paperfiles-calibre.part"

        private const val OK = 0
        private const val SET_CALIBRE_DEVICE_INFO = 1
        private const val SET_CALIBRE_DEVICE_NAME = 2
        private const val GET_DEVICE_INFORMATION = 3
        private const val TOTAL_SPACE = 4
        private const val FREE_SPACE = 5
        private const val GET_BOOK_COUNT = 6
        private const val SEND_BOOKLISTS = 7
        private const val SEND_BOOK = 8
        private const val GET_INITIALIZATION_INFO = 9
        private const val NOOP = 12
        private const val DELETE_BOOK = 13
        private const val GET_BOOK_FILE_SEGMENT = 14
        private const val SEND_BOOK_METADATA = 16
        private const val DISPLAY_MESSAGE = 17
        private const val CALIBRE_BUSY = 18
        private const val SET_LIBRARY_INFO = 19
        private const val ERROR = 20

        private const val MESSAGE_PASSWORD_ERROR = 1
        private const val MESSAGE_SHOW_TOAST = 3

        /**
         * Parses calibre's answer to a discovery datagram:
         * `calibre wireless device client (on HOST);CONTENT_SERVER_PORT,WIRELESS_PORT`.
         * Returns the host label and the wireless port, or null.
         */
        fun parseDiscoveryReply(text: String): Pair<String, Int>? {
            val semi = text.lastIndexOf(';')
            if (semi < 0 || !text.startsWith("calibre")) return null
            val port = text.substring(semi + 1).substringAfterLast(',').trim().toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            val head = text.substring(0, semi)
            val name = head.substringAfter("(on ", "").substringBeforeLast(')', "").trim()
            return name to port
        }

        /** "host", "host:port" or "[v6]:port" to host and port; null if it is not usable. */
        fun parseAddress(text: String): Pair<String, Int>? {
            val t = text.trim()
            if (t.isEmpty() || t.any { it.isWhitespace() || it == '/' }) return null
            val host: String
            val portText: String?
            if (t.startsWith("[")) {
                val close = t.indexOf(']')
                if (close < 2) return null
                host = t.substring(1, close)
                val rest = t.substring(close + 1)
                portText = if (rest.isEmpty()) null else if (rest.startsWith(":")) rest.substring(1) else return null
            } else if (t.count { it == ':' } == 1) {
                host = t.substringBefore(':')
                portText = t.substringAfter(':')
            } else if (t.contains(':')) {
                return null
            } else {
                host = t
                portText = null
            }
            if (host.isEmpty()) return null
            val port = if (portText == null) DEFAULT_PORT else portText.toIntOrNull() ?: return null
            return if (port in 1..65535) host to port else null
        }

        /**
         * Turns the path calibre asks for into a safe relative path, or null if nothing usable is
         * left or the extension is not one of [allowed]. Every segment is cleaned on its own: no
         * empty, "." or ".." segments, no leading dots (hidden files, and our temp name), no control
         * or FAT-illegal characters, at most [MAX_SEGMENT_BYTES] bytes, at most [MAX_DEPTH] levels.
         * Backslashes count as separators; a leading "/" is just an empty segment.
         */
        fun safeLpath(raw: String, allowed: Collection<String>): String? {
            val parts = raw.replace('\\', '/').split('/')
            if (parts.isEmpty()) return null
            val name = parts.last()
            val dot = name.lastIndexOf('.')
            if (dot < 0) return null
            val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
            if (ext !in allowed) return null
            val base = cleanSegment(name.substring(0, dot), MAX_SEGMENT_BYTES - ext.length - 1).ifEmpty { "book" }
            val dirs = parts.dropLast(1).map { cleanSegment(it, MAX_SEGMENT_BYTES) }.filter { it.isNotEmpty() }
            return (dirs.takeLast(MAX_DEPTH - 1) + "$base.$ext").joinToString("/")
        }

        private fun cleanSegment(raw: String, maxBytes: Int): String {
            val sb = StringBuilder(raw.length)
            for (ch in raw) {
                when {
                    ch == '\u0000' -> {}
                    ch < ' ' || ch == '\u007f' || ch in ":*?\"<>|" -> sb.append('_')
                    else -> sb.append(ch)
                }
            }
            // Leading dots would hide the file (or spell "." / ".."); trailing dots and spaces break FAT.
            var s = sb.toString().trim().trimStart('.').trimEnd('.', ' ').trim()
            if (s.toByteArray(Charsets.UTF_8).size > maxBytes) {
                var bytes = 0
                var end = 0
                while (end < s.length) {
                    val cp = s.codePointAt(end)
                    val n = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
                    if (bytes + n > maxBytes) break
                    bytes += n
                    end += Character.charCount(cp)
                }
                s = s.substring(0, end).trimEnd('.', ' ').trim()
            }
            return s
        }

        private fun sha1Hex(text: String): String =
            MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private fun str(o: JSONObject?, key: String): String = o?.opt(key) as? String ?: ""
    }

    /** Messages calibre shows on the computer; they are not part of the reader's UI. */
    private object Text {
        const val NO_SPACE = "Not enough free space on the reader."
        const val BAD_NAME = "The reader does not accept this file name or format."
        const val WRITE_FAILED = "The reader could not save this book."
    }

    /** Saved password, or null for none. Read when calibre asks. */
    @Volatile var password: String? = null

    /** "host:port" to skip discovery, or null to broadcast. Takes effect on the next connection attempt. */
    @Volatile var manualAddress: String? = null

    /** Where discovery datagrams go. Defaults to every interface's broadcast address. Tests override it. */
    @Volatile var broadcastTargets: () -> List<InetAddress> = ::interfaceBroadcasts

    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    @Volatile private var udp: DatagramSocket? = null
    private val wakeLock = ReentrantLock()
    private val wakeUp = wakeLock.newCondition()
    private var woken = false // guarded by wakeLock
    private var holdReleased = false // guarded by wakeLock

    private val index = Index(File(indexDir, "calibre_device_" + sha1Hex(root.absolutePath).take(16) + ".json"))
    private var rootCanonical = ""

    // ---- Control (any thread) ----------------------------------------------------------------

    fun start() {
        running = true
        Thread(::run, "CalibreDevice").apply { isDaemon = true }.start()
    }

    /** Disconnects and ends the worker. Closing a socket only wakes blocked I/O; it does not block. */
    fun stop() {
        running = false
        closeQuietly(socket)
        udp?.close()
        wake(release = true)
    }

    /** The user asked to connect now: leaves a waiting state (ejected, password, failed) and skips any back-off. */
    fun retry() = wake(release = true)

    /** The network came or went: a lost network drops the connection; either way try again soon. */
    fun networkChanged(available: Boolean) {
        if (!available) closeQuietly(socket)
        wake(release = false)
    }

    private fun wake(release: Boolean) {
        wakeLock.withLock {
            woken = true
            if (release) holdReleased = true
            wakeUp.signalAll()
        }
    }

    /** Sleeps up to [ms] (forever if 0) or until woken. Returns true if woken. */
    private fun sleep(ms: Long, untilReleased: Boolean = false): Boolean {
        wakeLock.withLock {
            val end = System.currentTimeMillis() + ms
            while (running) {
                if (untilReleased && holdReleased) break
                if (!untilReleased && woken) break
                if (ms == 0L) {
                    wakeUp.await()
                } else {
                    val left = end - System.currentTimeMillis()
                    if (left <= 0) return false
                    wakeUp.await(left, TimeUnit.MILLISECONDS)
                }
            }
            woken = false
            holdReleased = false
            return true
        }
    }

    // ---- Worker ------------------------------------------------------------------------------

    private enum class End { LOST, EARLY_CLOSE, EJECTED, PASSWORD, BUSY, UNREACHABLE }

    private fun run() {
        File(root, TEMP_NAME).delete()
        var backoff = 0
        var earlyCloses = 0
        while (running) {
            val manual = manualAddress?.let { parseAddress(it) }
            val target: Triple<InetAddress, Int, String>?
            if (manual != null) {
                status(Status(State.SEARCHING, host = manual.first))
                target = try {
                    Triple(InetAddress.getByName(manual.first), manual.second, manual.first)
                } catch (_: IOException) {
                    null
                }
            } else {
                val targets = try { broadcastTargets() } catch (_: Exception) { emptyList() }
                status(Status(if (targets.isEmpty()) State.NO_NETWORK else State.SEARCHING))
                target = if (targets.isEmpty()) null else discover(targets)
            }
            if (!running) break
            val end = if (target == null) End.UNREACHABLE else session(target.first, target.second, target.third)
            if (!running) break
            when (end) {
                End.UNREACHABLE -> {
                    if (sleep(SEARCH_BACKOFF_MS[backoff])) backoff = 0
                    else backoff = minOf(backoff + 1, SEARCH_BACKOFF_MS.size - 1)
                    continue
                }
                End.LOST -> {
                    earlyCloses = 0
                    status(Status(State.SEARCHING, host = target?.third ?: ""))
                    sleep(SEARCH_BACKOFF_MS[0])
                }
                End.EARLY_CLOSE -> {
                    if (++earlyCloses >= MAX_EARLY_CLOSES) {
                        earlyCloses = 0
                        status(Status(State.FAILED, host = target?.third ?: ""))
                        sleep(0, untilReleased = true)
                    } else {
                        sleep(SEARCH_BACKOFF_MS[1])
                    }
                }
                End.BUSY -> {
                    status(Status(State.BUSY, host = target?.third ?: ""))
                    sleep(BUSY_WAIT_MS)
                }
                End.EJECTED -> {
                    earlyCloses = 0
                    status(Status(State.EJECTED, host = target?.third ?: ""))
                    sleep(0, untilReleased = true)
                }
                End.PASSWORD -> {
                    earlyCloses = 0
                    val state = if (password.isNullOrEmpty()) State.PASSWORD_NEEDED else State.PASSWORD_WRONG
                    status(Status(state, host = target?.third ?: ""))
                    sleep(0, untilReleased = true)
                }
            }
            backoff = 0
        }
    }

    private fun status(s: Status) {
        if (running) listener.onStatus(s)
    }

    /** Broadcasts a datagram to every calibre port and returns the first calibre that answers. */
    private fun discover(targets: List<InetAddress>): Triple<InetAddress, Int, String>? {
        val s = try { DatagramSocket() } catch (_: IOException) { return null }
        udp = s
        try {
            s.broadcast = true
            val hello = byteArrayOf('h'.code.toByte(), 'i'.code.toByte())
            for (addr in targets) for (port in BROADCAST_PORTS) {
                try { s.send(DatagramPacket(hello, hello.size, addr, port)) } catch (_: IOException) {}
            }
            val buf = ByteArray(512)
            val end = System.currentTimeMillis() + DISCOVERY_WAIT_MS
            while (running) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) return null
                s.soTimeout = left.toInt()
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { return null }
                val (name, port) = parseDiscoveryReply(String(p.data, 0, p.length, Charsets.UTF_8)) ?: continue
                return Triple(p.address, port, name.ifEmpty { p.address.hostAddress ?: "" })
            }
            return null
        } catch (_: IOException) {
            return null
        } finally {
            udp = null
            s.close()
        }
    }

    private fun interfaceBroadcasts(): List<InetAddress> {
        val out = ArrayList<InetAddress>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces() ?: return out) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    if (ia.address is Inet4Address) ia.broadcast?.let { if (it !in out) out.add(it) }
                }
            }
        } catch (_: Exception) {
            // Interfaces changing under us: try again on the next round.
        }
        if (out.isNotEmpty()) out.add(InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1)))
        return out
    }

    // ---- One connection ----------------------------------------------------------------------

    /** Per-connection state. */
    private class Conn(val input: InputStream, val out: OutputStream, val host: String) {
        var library = ""
        var handshaken = false
        /** Book list snapshot calibre refers to by position ("priKey") after GET_BOOK_COUNT. */
        var listed: List<String> = emptyList()
        var metadataLeft = 0
    }

    private fun session(addr: InetAddress, port: Int, host: String): End {
        val s = Socket()
        socket = s
        try {
            try {
                s.connect(InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS)
            } catch (_: IOException) {
                return End.UNREACHABLE
            }
            // Only now: a refused attempt while searching should not cost an extra e-ink redraw.
            status(Status(State.CONNECTING, host = host))
            s.soTimeout = READ_TIMEOUT_MS
            s.tcpNoDelay = true
            if (!running) return End.LOST
            // A "connect now" tapped before this connection must not skip the next waiting state.
            wakeLock.withLock { woken = false; holdReleased = false }
            rootCanonical = root.canonicalPath
            index.load()
            if (index.prune()) index.save()
            val c = Conn(BufferedInputStream(s.getInputStream(), PACKET_LEN), BufferedOutputStream(s.getOutputStream(), PACKET_LEN), host)
            while (running) {
                val msg = readMessage(c.input) ?: return if (c.handshaken) End.LOST else End.EARLY_CLOSE
                val op = msg.optInt(0, -1)
                val args = msg.optJSONObject(1) ?: JSONObject()
                val end = handle(c, op, args)
                if (end != null) return end
            }
            return End.LOST
        } catch (_: IOException) {
            return End.LOST
        } catch (_: RuntimeException) {
            // Malformed JSON (JSONException) or a message of the wrong shape: drop the connection.
            return End.LOST
        } finally {
            socket = null
            closeQuietly(s)
            File(root, TEMP_NAME).delete()
        }
    }

    /** Handles one message; returns non-null when the connection is over. */
    private fun handle(c: Conn, op: Int, args: JSONObject): End? {
        when (op) {
            GET_INITIALIZATION_INFO -> {
                c.library = str(args, "currentLibraryName")
                send(c, OK, initInfo(args))
                status(Status(State.CONNECTING, host = c.host, library = c.library))
            }
            DISPLAY_MESSAGE -> {
                send(c, OK, JSONObject())
                when (args.optInt("messageKind")) {
                    MESSAGE_PASSWORD_ERROR -> return End.PASSWORD
                    MESSAGE_SHOW_TOAST -> str(args, "message").let { if (it.isNotEmpty()) listener.onCalibreMessage(it) }
                }
            }
            GET_DEVICE_INFORMATION -> {
                // calibre asks this only after it accepted the handshake (and the password).
                c.handshaken = true
                val info = index.deviceInfo ?: JSONObject().put("device_name", deviceName)
                send(c, OK, JSONObject().put("device_info", info).put("version", "1").put("device_version", "1"))
                status(Status(State.CONNECTED, host = c.host, library = c.library))
            }
            SET_CALIBRE_DEVICE_INFO -> {
                // Includes device_store_uuid, which calibre keys its metadata cache on: keep it per folder.
                index.deviceInfo = args
                index.save()
                send(c, OK, JSONObject())
            }
            SET_CALIBRE_DEVICE_NAME -> {
                val name = str(args, "name")
                if (name.isNotEmpty()) {
                    index.deviceInfo = (index.deviceInfo ?: JSONObject()).put("device_name", name)
                    index.save()
                }
                send(c, OK, JSONObject())
            }
            TOTAL_SPACE -> send(c, OK, JSONObject().put("total_space_on_device", root.totalSpace))
            FREE_SPACE -> send(c, OK, JSONObject().put("free_space_on_device", root.usableSpace))
            SET_LIBRARY_INFO -> send(c, OK, JSONObject())
            GET_BOOK_COUNT -> sendBookList(c, args.optBoolean("willUseCachedMetadata"))
            SEND_BOOKLISTS -> {
                // No reply. SEND_BOOK_METADATA messages for changed books follow.
                c.metadataLeft = args.optInt("count")
                status(Status(State.CONNECTED, host = c.host, library = c.library))
            }
            SEND_BOOK_METADATA -> {
                val data = args.optJSONObject("data")
                val lpath = str(data, "lpath")
                val entry = index.books[lpath]
                if (data != null && entry != null) {
                    data.remove("thumbnail")
                    data.put("lpath", lpath).put("size", entry.size)
                    entry.meta = data
                }
                if (--c.metadataLeft <= 0 || args.optInt("index") + 1 >= args.optInt("count")) {
                    c.metadataLeft = 0
                    index.save()
                }
            }
            SEND_BOOK -> receiveBook(c, args)
            DELETE_BOOK -> deleteBooks(c, args.optJSONArray("lpaths") ?: JSONArray())
            GET_BOOK_FILE_SEGMENT -> sendFile(c, str(args, "lpath"))
            NOOP -> return noop(c, args)
            CALIBRE_BUSY -> {
                // calibre sends this on the connected device's socket when a second one knocks; ignore it then.
                if (!c.handshaken) return End.BUSY
            }
            else -> {} // Unknown: calibre may not expect an answer, so sending one could desync the stream.
        }
        return null
    }

    private fun initInfo(args: JSONObject): JSONObject {
        val challenge = str(args, "passwordChallenge")
        val hash = if (challenge.isEmpty()) "" else sha1Hex((password ?: "") + challenge)
        val lengths = JSONObject()
        // calibre shortens its paths by this much per format; the folder path eats into the 250 it allows.
        val used = minOf(root.absolutePath.length + 1, 120)
        for (e in extensions) lengths.put(e, used)
        return JSONObject()
            .put("versionOK", args.optInt("serverProtocolVersion", PROTOCOL_VERSION) == PROTOCOL_VERSION)
            .put("maxBookContentPacketLen", PACKET_LEN)
            .put("acceptedExtensions", JSONArray(extensions))
            .put("extensionPathLengths", lengths)
            .put("canStreamBooks", true)
            .put("canStreamMetadata", true)
            .put("canReceiveBookBinary", true)
            .put("canDeleteMultipleBooks", true)
            .put("canUseCachedMetadata", true)
            .put("cacheUsesLpaths", true)
            .put("canSendOkToSendbook", true)
            .put("canAcceptLibraryInfo", false) // the library's whole field list: large, and unused here
            .put("willAskForUpdateBooks", false)
            .put("setTempMarkWhenReadInfoSynced", false)
            .put("useUuidFileNames", false)
            .put("coverHeight", COVER_HEIGHT)
            .put("deviceKind", deviceModel)
            .put("deviceName", deviceName)
            .put("appName", APP_NAME)
            .put("ccVersionNumber", 1)
            .put("passwordHash", hash)
    }

    private fun noop(c: Conn, args: JSONObject): End? {
        when {
            args.optBoolean("ejecting") -> {
                send(c, OK, JSONObject())
                return End.EJECTED
            }
            // After a cached book list: how many full records calibre wants (no reply)…
            args.has("count") -> {}
            // …and then each of them by position.
            args.has("priKey") -> {
                val lpath = c.listed.getOrNull(args.optInt("priKey", -1))
                send(c, OK, lpath?.let { index.books[it]?.meta } ?: JSONObject())
            }
            else -> send(c, OK, JSONObject())
        }
        return null
    }

    /**
     * Answers GET_BOOK_COUNT. With calibre's metadata cache only a short key per book goes over
     * (uuid, lpath, last_modified); calibre then asks for the full record of any book it misses.
     */
    private fun sendBookList(c: Conn, cached: Boolean) {
        c.listed = index.books.keys.toList()
        send(c, OK, JSONObject().put("count", c.listed.size).put("willStream", true).put("willScan", true))
        for ((i, lpath) in c.listed.withIndex()) {
            val meta = index.books.getValue(lpath).meta
            if (cached) {
                val lastMod = meta.opt("last_modified") as? String ?: "None"
                send(c, OK, JSONObject()
                    .put("priKey", i)
                    .put("uuid", str(meta, "uuid"))
                    .put("lpath", lpath)
                    .put("extension", "." + lpath.substringAfterLast('.'))
                    .put("last_modified", lastMod))
            } else {
                send(c, OK, meta)
            }
        }
        status(Status(State.CONNECTED, host = c.host, library = c.library))
    }

    // ---- Receiving -----------------------------------------------------------------------------

    private fun receiveBook(c: Conn, args: JSONObject) {
        val length = args.optLong("length", -1)
        val meta = args.optJSONObject("metadata") ?: JSONObject()
        val title = str(meta, "title").ifEmpty { str(args, "lpath").substringAfterLast('/') }
        val thisBook = args.optInt("thisBook") + 1
        val total = maxOf(args.optInt("totalBooks"), thisBook)
        val canRefuse = args.optBoolean("wantsSendOkToSendbook")
        status(Status(State.RECEIVING, host = c.host, library = c.library, title = title, book = thisBook, books = total))

        fun refuse(problem: Problem, text: String) {
            listener.onProblem(problem, title)
            if (canRefuse) send(c, ERROR, JSONObject().put("message", text))
            else drain(c.input, maxOf(length, 0))
        }

        if (length < 0) return refuse(Problem.WRITE_FAILED, Text.WRITE_FAILED)
        val wanted = safeLpath(str(args, "lpath"), extensions) ?: return refuse(Problem.BAD_NAME, Text.BAD_NAME)
        if (root.usableSpace < length + SPACE_MARGIN) return refuse(Problem.NO_SPACE, Text.NO_SPACE)
        val lpath = chooseLpath(wanted) ?: return refuse(Problem.WRITE_FAILED, Text.WRITE_FAILED)
        val target = File(root, lpath)
        val created = makeParents(target) ?: return refuse(Problem.WRITE_FAILED, Text.WRITE_FAILED)
        val temp = File(root, TEMP_NAME)
        val out = try {
            FileOutputStream(temp)
        } catch (_: IOException) {
            removeEmptyDirs(target.parentFile, created.toMutableSet())
            return refuse(Problem.WRITE_FAILED, Text.WRITE_FAILED)
        }
        // calibre takes our lpath as the book's path on the device from here on.
        if (canRefuse) send(c, OK, JSONObject().put("lpath", lpath))

        var writeFailed = false
        try {
            out.use {
                val buf = ByteArray(64 * 1024)
                var left = length
                while (left > 0) {
                    val n = c.input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw EOFException()
                    left -= n
                    if (!writeFailed) {
                        try { it.write(buf, 0, n) } catch (_: IOException) { writeFailed = true }
                    }
                }
                if (!writeFailed) try { it.fd.sync() } catch (_: IOException) { writeFailed = true }
            }
        } catch (e: IOException) {
            // The connection broke mid-book: leave nothing half-written behind.
            temp.delete()
            removeEmptyDirs(target.parentFile, created.toMutableSet())
            throw e
        }
        if (writeFailed || !moveInto(temp, target)) {
            temp.delete()
            removeEmptyDirs(target.parentFile, created.toMutableSet())
            listener.onProblem(Problem.WRITE_FAILED, title)
            return
        }
        meta.remove("thumbnail")
        meta.put("lpath", lpath).put("size", length)
        index.books[lpath] = Entry(length, meta)
        index.dirs.addAll(created)
        index.save()
        listener.onBookReceived(target, title)
        if (thisBook >= total) status(Status(State.CONNECTED, host = c.host, library = c.library))
    }

    /**
     * [wanted] if it is free or holds a book this class put there (calibre re-sending a book means
     * "replace it"); otherwise the first free "name (n).ext", so a file of the user's is never overwritten.
     */
    private fun chooseLpath(wanted: String): String? {
        if (owns(wanted) || !File(root, wanted).exists() && inside(File(root, wanted))) return wanted
        val dot = wanted.lastIndexOf('.')
        for (n in 2..99) {
            val candidate = wanted.substring(0, dot) + " ($n)" + wanted.substring(dot)
            if (candidate !in index.books && !File(root, candidate).exists() && inside(File(root, candidate))) return candidate
        }
        return null
    }

    /** True if [lpath] is in the index and the file there is still the one we wrote. */
    private fun owns(lpath: String): Boolean {
        val entry = index.books[lpath] ?: return false
        val f = File(root, lpath)
        return f.isFile && f.length() == entry.size && inside(f)
    }

    /** True if [f] (or, if it does not exist yet, its nearest existing ancestor) resolves inside [root]. */
    private fun inside(f: File): Boolean {
        var p: File? = f
        while (p != null && !p.exists()) p = p.parentFile
        if (p == null) return false
        val c = try { p.canonicalPath } catch (_: IOException) { return false }
        return c == rootCanonical || c.startsWith(rootCanonical + File.separator)
    }

    /** Creates the missing folders above [target]; returns the ones created (relative), or null on failure. */
    private fun makeParents(target: File): List<String>? {
        val missing = ArrayList<File>()
        var p = target.parentFile
        while (p != null && !p.exists()) {
            missing.add(p)
            p = p.parentFile
        }
        if (!inside(target)) return null
        val created = ArrayList<String>()
        for (d in missing.asReversed()) {
            if (!d.mkdir() && !d.isDirectory) {
                removeEmptyDirs(target.parentFile, created.toMutableSet())
                return null
            }
            created.add(d.relativeTo(root).invariantSeparatorsPath)
        }
        return if (inside(target)) created else null
    }

    private fun moveInto(temp: File, target: File): Boolean = try {
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (_: IOException) {
        false
    }

    private fun drain(input: InputStream, length: Long) {
        val buf = ByteArray(64 * 1024)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw EOFException()
            left -= n
        }
    }

    // ---- Deleting and sending back -------------------------------------------------------------

    /** One OK first, then one OK with the uuid per path, as calibre reads them. */
    private fun deleteBooks(c: Conn, lpaths: JSONArray) {
        send(c, OK, JSONObject())
        var changed = false
        for (i in 0 until lpaths.length()) {
            val lpath = lpaths.opt(i) as? String ?: ""
            val entry = index.books[lpath]
            var uuid = ""
            if (entry != null) {
                uuid = str(entry.meta, "uuid")
                val f = File(root, lpath)
                // Only the file we wrote: if the user replaced it since, just forget it.
                if (owns(lpath) && f.delete()) {
                    removeEmptyDirs(f.parentFile, index.dirs)
                    listener.onBookDeleted(f)
                }
                index.books.remove(lpath)
                changed = true
            }
            send(c, OK, JSONObject().put("uuid", uuid))
        }
        if (changed) index.save()
    }

    /** Removes [dir] and its parents while they are empty, inside [root] and listed in [ours]. */
    private fun removeEmptyDirs(dir: File?, ours: MutableSet<String>) {
        var d = dir
        while (d != null && d.absolutePath != root.absolutePath) {
            val rel = d.relativeTo(root).invariantSeparatorsPath
            if (rel !in ours || !d.isDirectory || (d.list()?.isNotEmpty() != false) || !d.delete()) return
            ours.remove(rel)
            d = d.parentFile
        }
    }

    /** GET_BOOK_FILE_SEGMENT: calibre copying a book back. Only books in the index. */
    private fun sendFile(c: Conn, lpath: String) {
        val f = File(root, lpath)
        if (!owns(lpath)) {
            send(c, NOOP, JSONObject()) // calibre reports a failed request
            return
        }
        val stream = try { FileInputStream(f) } catch (_: IOException) { send(c, NOOP, JSONObject()); return }
        stream.use {
            val size = f.length()
            send(c, OK, JSONObject().put("fileLength", size), flush = false)
            val buf = ByteArray(64 * 1024)
            var left = size
            while (left > 0) {
                val n = it.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) {
                    // The file shrank under us: pad so calibre's byte count still matches.
                    buf.fill(0)
                    while (left > 0) {
                        val k = minOf(buf.size.toLong(), left).toInt()
                        c.out.write(buf, 0, k)
                        left -= k
                    }
                    break
                }
                c.out.write(buf, 0, n)
                left -= n
            }
            c.out.flush()
        }
    }

    // ---- Framing -------------------------------------------------------------------------------

    /** Reads `<length>[...]`; null on a clean end of stream before a message starts. */
    private fun readMessage(input: InputStream): JSONArray? {
        var len = 0L
        var digits = 0
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (digits == 0) return null
                throw EOFException()
            }
            if (b == '['.code) break
            if (b !in '0'.code..'9'.code || ++digits > 9) throw IOException("bad frame")
            len = len * 10 + (b - '0'.code)
        }
        if (len < 2 || len > MAX_MESSAGE) throw IOException("bad length")
        val data = ByteArray(len.toInt())
        data[0] = '['.code.toByte()
        var pos = 1
        while (pos < data.size) {
            val n = input.read(data, pos, data.size - pos)
            if (n < 0) throw EOFException()
            pos += n
        }
        return JSONArray(String(data, Charsets.UTF_8))
    }

    private fun send(c: Conn, op: Int, args: JSONObject, flush: Boolean = true) {
        val body = JSONArray().put(op).put(args).toString().toByteArray(Charsets.UTF_8)
        c.out.write(body.size.toString().toByteArray(Charsets.US_ASCII))
        c.out.write(body)
        if (flush) c.out.flush()
    }

    private fun closeQuietly(s: Socket?) {
        try { s?.close() } catch (_: IOException) {}
    }

    // ---- Index -----------------------------------------------------------------------------------

    private class Entry(val size: Long, var meta: JSONObject)

    /**
     * What this class has put under [root]: lpath -> size and calibre's metadata (without the cover
     * thumbnail), the folders it created, and calibre's device record for this folder.
     */
    private inner class Index(private val file: File) {
        val books = LinkedHashMap<String, Entry>()
        val dirs = HashSet<String>()
        var deviceInfo: JSONObject? = null

        fun load() {
            books.clear()
            dirs.clear()
            deviceInfo = null
            val o = try { JSONObject(file.readText()) } catch (_: Exception) { return }
            deviceInfo = o.optJSONObject("deviceInfo")
            val list = o.optJSONArray("books") ?: JSONArray()
            for (i in 0 until list.length()) {
                val b = list.optJSONObject(i) ?: continue
                val lpath = str(b, "lpath")
                val meta = b.optJSONObject("metadata") ?: continue
                // Never trust a path that would not have passed the checks on the way in.
                if (lpath.isEmpty() || safeLpath(lpath, extensions) != lpath) continue
                books[lpath] = Entry(b.optLong("size", -1), meta)
            }
            val d = o.optJSONArray("dirs") ?: JSONArray()
            for (i in 0 until d.length()) (d.opt(i) as? String)?.let { dirs.add(it) }
        }

        /** Drops books that are gone or were changed by someone else. Returns true if anything changed. */
        fun prune(): Boolean {
            val before = books.size
            books.entries.removeAll { (lpath, e) ->
                val f = File(root, lpath)
                !f.isFile || f.length() != e.size || !inside(f)
            }
            return books.size != before
        }

        fun save() {
            val list = JSONArray()
            for ((lpath, e) in books) list.put(JSONObject().put("lpath", lpath).put("size", e.size).put("metadata", e.meta))
            val o = JSONObject()
                .put("version", 1)
                .put("dir", root.absolutePath)
                .put("books", list)
                .put("dirs", JSONArray(dirs.toList()))
            deviceInfo?.let { o.put("deviceInfo", it) }
            val tmp = File(file.path + ".tmp")
            try {
                file.parentFile?.mkdirs()
                tmp.writeText(o.toString())
                if (!tmp.renameTo(file)) {
                    file.delete()
                    tmp.renameTo(file)
                }
            } catch (_: IOException) {
                tmp.delete()
            }
        }
    }
}
