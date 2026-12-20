package com.dhiye.paperfiles.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.format.Formatter
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.dhiye.paperfiles.R
import com.dhiye.paperfiles.net.CalibreClient
import com.dhiye.paperfiles.net.CalibreClient.Book
import com.dhiye.paperfiles.net.CalibreClient.CalibreException
import com.dhiye.paperfiles.net.CalibreClient.Error
import com.dhiye.paperfiles.net.CalibreClient.Library
import com.dhiye.paperfiles.net.CalibreClient.Sort
import com.dhiye.paperfiles.util.Locales
import com.dhiye.paperfiles.util.Prefs
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.text.NumberFormat
import java.util.concurrent.Executors

/**
 * Browses a Calibre content server and downloads books into [EXTRA_DIR].
 *
 * Only the id list of the current search is fetched whole (ids are tiny); book details are fetched
 * a page at a time, just before that page is shown, so a page turn is still one redraw. Browsing and
 * downloading run on two single-thread executors so a long download never blocks page turns.
 * Optional covers come from [CalibreCovers], which has its own thread for the same reason.
 * Sets RESULT_OK when at least one book was saved.
 */
class CalibreLibraryActivity : Activity(), BookListView.Listener {

    companion object {
        /** Absolute path of the folder downloads go to. */
        const val EXTRA_DIR = "dir"

        private const val PREFS = "calibre_library"
        private const val KEY_ADDRESS = "address"
        private const val KEY_USER = "user"
        private const val KEY_PASSWORD = "password"
        private const val KEY_LIBRARY = "library"
        private const val KEY_SORT = "sort"
        /** Off by default: every cover is a request and the page draws a second time when they arrive. */
        private const val KEY_COVERS = "covers"

        /** Each text change is an e-ink refresh, so progress moves at most this often. */
        private const val PROGRESS_MS = 500L
        /** Page loads faster than this show no "loading" text at all. */
        private const val LOADING_DELAY_MS = 500L
        private const val DISCOVERY_MS = 6000L
        private const val SERVICE_TYPE = "_calibre._tcp" // calibre/srv/bonjour.py
    }

    private class Job(val client: CalibreClient, val libraryId: String, val book: Book, val format: String)

    private lateinit var prefs: Prefs
    private lateinit var sp: SharedPreferences
    private lateinit var dir: File
    private lateinit var list: BookListView
    private lateinit var titleView: TextView
    private lateinit var messagePanel: View
    private lateinit var messageView: TextView
    private lateinit var retryButton: View
    private lateinit var addressButton: View
    private lateinit var statusText: TextView
    private lateinit var statusClose: ImageButton
    private lateinit var pageText: TextView

    private val io = Executors.newSingleThreadExecutor()
    private val dl = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    // Browsing state, main thread only.
    private var client: CalibreClient? = null
    private var libraries: List<Library> = emptyList()
    private var library: Library? = null
    private var query = ""
    private var sort = Sort.ADDED
    private var ids = IntArray(0)
    private val books = HashMap<Int, Book>()
    private val gone = HashSet<Int>()                      // ids the server no longer returns
    private val loading = HashMap<Int, MutableList<() -> Unit>>() // page -> callbacks waiting for it
    private var generation = 0                              // bumps on every new list; stale results are dropped
    private var pendingTurn = -1
    private var bookCount = 0
    private var badSearch = false
    private var notice: String? = null                      // last download result, shown in the info line

    // Downloads.
    private val downloaded = HashSet<String>()              // "library/id" taken in this session
    @Volatile private var downloadGen = 0                   // bumping it cancels running and queued downloads
    private var waiting = 0
    private var current: Job? = null
    private var progressDone = 0L
    private var progressTotal = -1L

    private var covers: CalibreCovers? = null

    // Discovery.
    private var discovery: NsdManager.DiscoveryListener? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Locales.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_DIR) ?: return finish()
        dir = File(path)
        setContentView(R.layout.activity_calibre_library)
        prefs = Prefs(this)
        sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        sort = Sort.entries.firstOrNull { it.name == sp.getString(KEY_SORT, null) } ?: Sort.ADDED

        list = findViewById(R.id.list)
        titleView = findViewById(R.id.title)
        messagePanel = findViewById(R.id.message_panel)
        messageView = findViewById(R.id.message)
        retryButton = findViewById(R.id.btn_retry)
        addressButton = findViewById(R.id.btn_address)
        statusText = findViewById(R.id.status_text)
        statusClose = findViewById(R.id.btn_status_close)
        pageText = findViewById(R.id.page_text)
        list.listener = this
        list.textSizeLevel = prefs.textSize
        list.rowAt = ::rowAt
        list.coverAt = ::coverAt
        if (sp.getBoolean(KEY_COVERS, false)) setCovers(true)

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_prev).setOnClickListener { turn(-1) }
        findViewById<View>(R.id.btn_next).setOnClickListener { turn(1) }
        findViewById<View>(R.id.btn_search).setOnClickListener { if (library != null) promptSearch() }
        findViewById<View>(R.id.btn_sort).setOnClickListener { if (library != null) chooseSort() }
        findViewById<View>(R.id.btn_more).setOnClickListener { showMore() }
        retryButton.setOnClickListener { sp.getString(KEY_ADDRESS, null)?.let { connect(it) } }
        addressButton.setOnClickListener { promptAddress() }
        statusClose.setOnClickListener {
            when {
                current != null || waiting > 0 -> cancelDownloads()
                query.isNotEmpty() -> setQuery("")
            }
        }

        val saved = sp.getString(KEY_ADDRESS, null)
        if (saved != null) {
            connect(saved)
        } else {
            showMessage(getString(R.string.calibre_lib_not_connected), retry = false)
            promptAddress()
        }
    }

    override fun onDestroy() {
        cancelDownloads()
        stopDiscovery()
        covers?.shutdown()
        io.shutdown()
        dl.shutdown() // a running download sees the cancel and removes its .part file
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---- Connecting ----------------------------------------------------------------------------

    /** Libraries, then the id list and the first page of the remembered (or default) library. */
    private fun connect(base: String) {
        val c = CalibreClient(base)
        if (sp.getString(KEY_ADDRESS, null) == base) {
            c.username = sp.getString(KEY_USER, null)
            c.password = sp.getString(KEY_PASSWORD, null)
        }
        client = c
        library = null
        val gen = ++generation
        showMessage(getString(R.string.calibre_lib_connecting, CalibreClient.displayAddress(base)), retry = false, address = false)
        val wantedLibrary = sp.getString(KEY_LIBRARY, null)
        val perPage = list.rowsPerPage
        val q = query
        val s = sort
        io.execute {
            try {
                val info = c.libraryInfo()
                val lib = info.libraries.firstOrNull { it.id == wantedLibrary }
                    ?: info.libraries.firstOrNull { it.id == info.defaultId } ?: info.libraries[0]
                val result = fetchList(c, lib, q, s, perPage)
                onMain(gen) {
                    sp.edit().putString(KEY_ADDRESS, base).apply()
                    saveCredentials(c)
                    libraries = info.libraries
                    showList(lib, result)
                }
            } catch (e: CalibreException) {
                onMain(gen) { connectFailed(c, e) }
            }
        }
    }

    private fun saveCredentials(c: CalibreClient) {
        val user = c.username
        // A server that let us in without a password: forget one saved for another server.
        if (user.isNullOrEmpty()) sp.edit().remove(KEY_USER).remove(KEY_PASSWORD).apply()
        else sp.edit().putString(KEY_USER, user).putString(KEY_PASSWORD, c.password).apply()
    }

    private fun connectFailed(c: CalibreClient, e: CalibreException) {
        when (e.error) {
            Error.AUTH_REQUIRED -> promptLogin(c, wrong = false)
            Error.AUTH_FAILED -> promptLogin(c, wrong = true)
            else -> showMessage(errorText(e, c.baseUrl), retry = true)
        }
    }

    private class ListResult(val ids: IntArray, val books: Map<Int, Book>, val requested: List<Int>, val badSearch: Boolean)

    /** Blocking: the id list for [q] and the details of its first page. */
    private fun fetchList(c: CalibreClient, lib: Library, q: String, s: Sort, perPage: Int): ListResult {
        val found = try {
            c.search(lib.id, q, s)
        } catch (e: CalibreException) {
            if (e.error != Error.BAD_SEARCH) throw e
            return ListResult(IntArray(0), emptyMap(), emptyList(), badSearch = true)
        }
        val first = found.take(perPage.coerceAtLeast(1))
        return ListResult(found, c.books(lib.id, first), first, badSearch = false)
    }

    private fun showList(lib: Library, result: ListResult) {
        if (library?.id != lib.id) {
            books.clear()
            gone.clear()
        }
        library = lib
        sp.edit().putString(KEY_LIBRARY, lib.id).apply()
        ids = result.ids
        absorb(result.requested, result.books)
        loading.clear()
        pendingTurn = -1
        badSearch = result.badSearch
        bookCount = ids.size
        titleView.text = lib.name
        list.emptyMessage = getString(
            when {
                badSearch -> R.string.calibre_lib_err_bad_search
                query.isNotEmpty() -> R.string.calibre_lib_no_results
                else -> R.string.calibre_lib_empty
            },
        )
        messagePanel.visibility = View.GONE
        notice = null
        list.setCount(ids.size, 0)
        showInfo()
    }

    /** Reloads the current library with the current search and sort. */
    private fun reload() {
        val c = client ?: return
        val lib = library ?: return
        val gen = ++generation
        val perPage = list.rowsPerPage
        val q = query
        val s = sort
        io.execute {
            try {
                val result = fetchList(c, lib, q, s, perPage)
                onMain(gen) { showList(lib, result) }
            } catch (e: CalibreException) {
                onMain(gen) { connectFailed(c, e) }
            }
        }
    }

    private fun switchLibrary(lib: Library) {
        if (lib.id == library?.id) return
        query = ""
        books.clear()
        gone.clear()
        library = lib
        reload()
    }

    // ---- Pages ---------------------------------------------------------------------------------

    private fun absorb(requested: List<Int>, got: Map<Int, Book>) {
        books.putAll(got)
        for (id in requested) if (id !in got) gone += id
    }

    private fun idsOfPage(page: Int): List<Int> {
        val per = list.rowsPerPage
        val from = page * per
        if (from >= ids.size || page < 0) return emptyList()
        return ids.asList().subList(from, minOf(ids.size, from + per))
    }

    private fun pageLoaded(page: Int) = idsOfPage(page).all { it in books || it in gone }

    /** Fetches the details missing for [page] (once, however often it is asked for), then runs [then]. */
    private fun loadPage(page: Int, then: () -> Unit) {
        if (pageLoaded(page)) return then()
        loading[page]?.let { it += then; return }
        val c = client ?: return
        val lib = library ?: return
        loading[page] = mutableListOf(then)
        val missing = idsOfPage(page).filter { it !in books && it !in gone }
        val gen = generation
        io.execute {
            try {
                val got = c.books(lib.id, missing)
                onMain(gen) {
                    absorb(missing, got)
                    loading.remove(page)?.forEach { it() }
                }
            } catch (e: CalibreException) {
                onMain(gen) {
                    loading.remove(page)
                    if (pendingTurn == page) pendingTurn = -1
                    if (e.error == Error.AUTH_REQUIRED || e.error == Error.AUTH_FAILED) connectFailed(c, e)
                    else notify(errorText(e, c.baseUrl))
                }
            }
        }
    }

    /** Loads the next page quietly so the next turn is instant. No redraw. */
    private fun prefetch(page: Int) {
        if (page < list.pageCount && !pageLoaded(page) && page !in loading) loadPage(page) {}
    }

    private fun turn(delta: Int) {
        if (library == null || messagePanel.visibility == View.VISIBLE) return
        val target = (list.page + delta).coerceIn(0, list.pageCount - 1)
        if (target == list.page) return
        if (pageLoaded(target)) {
            list.goToPage(target)
            return
        }
        pendingTurn = target
        main.removeCallbacks(loadingText)
        main.postDelayed(loadingText, LOADING_DELAY_MS)
        loadPage(target) {
            if (pendingTurn == target) {
                pendingTurn = -1
                main.removeCallbacks(loadingText)
                list.goToPage(target)
                showInfo() // undo "Loading…" if it was shown; a no-op otherwise
            }
        }
    }

    private val loadingText = Runnable { if (pendingTurn >= 0) setStatus(getString(R.string.calibre_lib_loading), null) }

    override fun onTurnRequest(delta: Int) = turn(delta)

    override fun onPageChanged(page: Int, pageCount: Int) {
        pageText.text = getString(R.string.page_indicator, page + 1, pageCount)
        if (library == null) return
        // After a resize the rows per page change and this page may hold books not loaded yet.
        if (!pageLoaded(page)) {
            covers?.cancel() // the batch for the page we left must not redraw this one
            loadPage(page) { if (list.page == page) { list.refresh(); requestCovers() } }
        } else {
            requestCovers()
            prefetch(page + 1)
        }
    }

    // ---- Covers --------------------------------------------------------------------------------

    private fun setCovers(on: Boolean) {
        covers?.shutdown()
        covers = if (on) CalibreCovers(this) else null
        list.showCovers = on
        if (on) requestCovers()
    }

    private fun coverKey(b: Book): String? {
        val c = client ?: return null
        val lib = library ?: return null
        return CalibreCovers.key(c.baseUrl, lib.id, b, coverSize())
    }

    private fun coverSize() = resources.getDimensionPixelSize(R.dimen.thumb_size)

    private fun coverAt(index: Int): android.graphics.Bitmap? {
        val cv = covers ?: return null
        val b = books[ids.getOrNull(index) ?: return null] ?: return null
        return coverKey(b)?.let { cv.cached(it) }
    }

    /**
     * Covers of the page on screen only (never the next one), in one batch and one redraw. Every
     * call replaces the batch before it, so a page turned away from never redraws the new one.
     */
    private fun requestCovers() {
        val cv = covers ?: return
        val c = client ?: return
        val lib = library ?: return
        val jobs = idsOfPage(list.page).mapNotNull { id ->
            val b = books[id] ?: return@mapNotNull null
            val key = coverKey(b) ?: return@mapNotNull null
            if (cv.needsLoad(key)) CalibreCovers.Job(key, lib.id, b.id) else null
        }
        val page = list.page
        cv.load(c, jobs, coverSize()) {
            if (covers === cv && client === c && library?.id == lib.id && list.page == page) list.refreshCovers()
        }
    }

    private fun rowAt(index: Int): BookListView.Row? {
        val id = ids.getOrNull(index) ?: return null
        val b = books[id] ?: return null
        val authors = b.authors.joinToString(", ")
        val formats = if (b.formats.isEmpty()) getString(R.string.calibre_lib_no_files)
        else CalibreClient.sortFormats(b.formats).joinToString(", ") { it.uppercase() }
        val size = b.bestFormat?.let { b.sizes[it] }
        val detail = if (size != null) getString(R.string.calibre_lib_row_details, authors, formats, size(size))
        else getString(R.string.calibre_lib_row_details_no_size, authors, formats)
        return BookListView.Row(b.title, detail, key(b) in downloaded)
    }

    // ---- Downloads -----------------------------------------------------------------------------

    override fun onRowClick(index: Int) {
        val b = books[ids.getOrNull(index) ?: return] ?: return
        val format = b.bestFormat ?: return notify(getString(R.string.calibre_lib_book_has_no_files))
        if (key(b) in downloaded) {
            AlertDialog.Builder(this)
                .setTitle(b.title)
                .setMessage(R.string.calibre_lib_already)
                .setPositiveButton(R.string.calibre_lib_download_again) { _, _ -> enqueue(b, format) }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        } else {
            enqueue(b, format)
        }
    }

    /** Long press: every format of the book, best first, with its size. */
    override fun onRowLongClick(index: Int) {
        val b = books[ids.getOrNull(index) ?: return] ?: return
        if (b.formats.isEmpty()) return notify(getString(R.string.calibre_lib_book_has_no_files))
        val formats = CalibreClient.sortFormats(b.formats)
        val labels = formats.map { f ->
            val s = b.sizes[f]
            if (s != null) getString(R.string.calibre_lib_format_size, f.uppercase(), size(s)) else f.uppercase()
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.calibre_lib_download_as))
            .setItems(labels.toTypedArray()) { _, i -> enqueue(b, formats[i]) }
            .show()
    }

    private fun enqueue(b: Book, format: String) {
        val job = Job(client ?: return, library?.id ?: return, b, format)
        val gen = downloadGen
        waiting++
        dl.execute { runDownload(job, gen) }
        showInfo()
    }

    /** On [dl]. Reports progress at most every [PROGRESS_MS]; e-ink pays for every change. */
    private fun runDownload(job: Job, gen: Int) {
        if (gen != downloadGen) {
            main.post { if (!isDestroyed) { waiting--; showInfo() } }
            return
        }
        main.post {
            if (isDestroyed) return@post
            waiting--
            current = job
            progressDone = 0
            progressTotal = job.book.sizes[job.format] ?: -1
            notice = null
            showInfo()
        }
        val name = CalibreClient.fileName(job.book.title, job.book.authors, job.format)
        var lastShown = SystemClock.uptimeMillis()
        try {
            val file = job.client.download(job.libraryId, job.book.id, job.format, dir, name, { gen != downloadGen }) { done, total ->
                val now = SystemClock.uptimeMillis()
                if (now - lastShown >= PROGRESS_MS) {
                    lastShown = now
                    main.post {
                        if (isDestroyed || current !== job) return@post
                        progressDone = done
                        if (total > 0) progressTotal = total
                        showInfo()
                    }
                }
            }
            main.post {
                if (isDestroyed) return@post
                current = null
                downloaded += "${job.libraryId}/${job.book.id}"
                setResult(RESULT_OK)
                notice = getString(R.string.calibre_lib_saved, file.name)
                showInfo()
                list.refresh() // the check mark; drawn in the same frame as the info line
            }
        } catch (e: CalibreException) {
            main.post {
                if (isDestroyed) return@post
                current = null
                notice = if (e.error == Error.CANCELLED) getString(R.string.calibre_lib_cancelled)
                else getString(R.string.calibre_lib_failed, job.book.title, errorText(e, job.client.baseUrl))
                showInfo()
                if (e.error == Error.AUTH_REQUIRED || e.error == Error.AUTH_FAILED) connectFailed(job.client, e)
            }
        }
    }

    private fun cancelDownloads() {
        downloadGen++
        client?.abort()
        current?.client?.abort()
    }

    private fun key(b: Book) = "${library?.id}/${b.id}"

    // ---- Info line -----------------------------------------------------------------------------

    /** The info line: download progress, else the last download result, else count or search. */
    private fun showInfo() {
        val job = current
        when {
            job != null || waiting > 0 -> {
                val lines = ArrayList<String>(2)
                if (job != null) {
                    lines += if (progressTotal > 0) getString(R.string.calibre_lib_progress, job.book.title, size(progressDone), size(progressTotal))
                    else getString(R.string.calibre_lib_progress_unknown, job.book.title, size(progressDone))
                }
                if (waiting > 0) lines += resources.getQuantityString(R.plurals.calibre_lib_waiting, waiting, number(waiting))
                setStatus(lines.joinToString("\n"), R.string.calibre_lib_cancel_download)
            }
            notice != null -> setStatus(notice!!, if (query.isNotEmpty()) R.string.calibre_lib_clear_search else null)
            library == null -> setStatus("", null)
            query.isNotEmpty() -> setStatus(
                resources.getQuantityString(R.plurals.calibre_lib_search_count, bookCount, number(bookCount), query),
                R.string.calibre_lib_clear_search,
            )
            else -> setStatus(resources.getQuantityString(R.plurals.calibre_lib_book_count, bookCount, number(bookCount)), null)
        }
    }

    /** Sets the info line only when something changed: every change is an e-ink refresh. */
    private fun setStatus(text: String, closeDescription: Int?) {
        if (statusText.text.toString() != text) statusText.text = text
        val visibility = if (closeDescription != null) View.VISIBLE else View.INVISIBLE
        if (statusClose.visibility != visibility) statusClose.visibility = visibility
        if (closeDescription != null) statusClose.contentDescription = getString(closeDescription)
    }

    private fun notify(text: String) {
        notice = text
        showInfo()
    }

    /** Covers the list with a message; [retry] adds "Try again", [address] adds "Server address". */
    private fun showMessage(text: String, retry: Boolean, address: Boolean = true) {
        messageView.text = text
        retryButton.visibility = if (retry) View.VISIBLE else View.GONE
        addressButton.visibility = if (address) View.VISIBLE else View.GONE
        messagePanel.visibility = View.VISIBLE
        if (library == null) titleView.setText(R.string.calibre_lib_title)
        showInfo()
    }

    private fun errorText(e: CalibreException, base: String): String {
        val address = CalibreClient.displayAddress(base)
        return when (e.error) {
            Error.UNREACHABLE -> getString(R.string.calibre_lib_err_unreachable, address)
            Error.NOT_CALIBRE -> getString(R.string.calibre_lib_err_not_calibre, address)
            Error.AUTH_REQUIRED, Error.AUTH_FAILED -> getString(R.string.calibre_lib_err_wrong_password)
            Error.FORBIDDEN -> getString(R.string.calibre_lib_err_forbidden)
            Error.NO_LIBRARIES -> getString(R.string.calibre_lib_err_no_libraries)
            Error.NOT_FOUND -> getString(R.string.calibre_lib_err_not_found)
            Error.BAD_SEARCH -> getString(R.string.calibre_lib_err_bad_search)
            Error.NO_SPACE -> getString(R.string.calibre_lib_err_no_space)
            Error.INTERRUPTED -> getString(R.string.calibre_lib_err_interrupted)
            Error.WRITE_FAILED -> getString(R.string.calibre_lib_err_write)
            Error.CANCELLED -> getString(R.string.calibre_lib_cancelled)
            Error.HTTP -> getString(R.string.calibre_lib_err_server, e.status)
        }
    }

    // ---- Dialogs -------------------------------------------------------------------------------

    private fun promptAddress(messageRes: Int = R.string.calibre_lib_address_help) {
        val saved = sp.getString(KEY_ADDRESS, null)
        val input = EditText(this).apply {
            setSingleLine(true)
            textSize = 18f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setHint(R.string.calibre_lib_address_hint)
            setText(saved?.let { CalibreClient.displayAddress(it) } ?: "")
            setSelection(text.length)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.calibre_lib_address_title)
            .setMessage(messageRes)
            .setView(framed(input))
            .setPositiveButton(R.string.calibre_lib_connect) { _, _ ->
                val base = CalibreClient.parseAddress(input.text.toString())
                if (base == null) promptAddress(R.string.calibre_lib_address_invalid) else connect(base)
            }
            .setNeutralButton(R.string.calibre_lib_find) { _, _ -> discover() }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    private fun promptLogin(c: CalibreClient, wrong: Boolean) {
        showMessage(getString(if (wrong) R.string.calibre_lib_err_wrong_password else R.string.calibre_lib_login_help), retry = true)
        val user = EditText(this).apply {
            setSingleLine(true)
            textSize = 18f
            setHint(R.string.calibre_lib_username)
            setText(c.username ?: sp.getString(KEY_USER, "") ?: "")
        }
        val pass = EditText(this).apply {
            setSingleLine(true)
            textSize = 18f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setHint(R.string.calibre_lib_password)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(user)
            addView(pass)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.calibre_lib_login_title)
            .setMessage(if (wrong) R.string.calibre_lib_err_wrong_password else R.string.calibre_lib_login_help)
            .setView(framed(box))
            .setPositiveButton(R.string.calibre_lib_sign_in) { _, _ ->
                // Credentials are tied to this address; connect() reads them back from the prefs.
                sp.edit().putString(KEY_ADDRESS, c.baseUrl)
                    .putString(KEY_USER, user.text.toString().trim())
                    .putString(KEY_PASSWORD, pass.text.toString())
                    .apply()
                connect(c.baseUrl)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        (if (user.text.isEmpty()) user else pass).requestFocus()
    }

    private fun promptSearch() {
        val input = EditText(this).apply {
            setSingleLine(true)
            textSize = 18f
            setHint(R.string.calibre_lib_search_hint)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setText(query)
            setSelection(0, text.length)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.calibre_lib_search)
            .setView(framed(input))
            .setPositiveButton(R.string.calibre_lib_search) { _, _ -> setQuery(input.text.toString().trim()) }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
        // The keyboard's own search / enter key submits too.
        input.setOnEditorActionListener { _, _, _ ->
            dialog.dismiss()
            setQuery(input.text.toString().trim())
            true
        }
    }

    private fun setQuery(q: String) {
        if (q == query && !badSearch) return
        query = q
        reload()
    }

    private fun chooseSort() {
        val labels = arrayOf<CharSequence>(
            getString(R.string.calibre_lib_sort_added),
            getString(R.string.calibre_lib_sort_title),
            getString(R.string.calibre_lib_sort_author),
        )
        val order = listOf(Sort.ADDED, Sort.TITLE, Sort.AUTHOR)
        AlertDialog.Builder(this)
            .setTitle(R.string.action_sort)
            .setSingleChoiceItems(labels, order.indexOf(sort)) { dialog, i ->
                dialog.dismiss()
                if (order[i] != sort) {
                    sort = order[i]
                    sp.edit().putString(KEY_SORT, sort.name).apply()
                    reload()
                }
            }
            .show()
    }

    private fun showMore() {
        val entries = ArrayList<Pair<CharSequence, () -> Unit>>()
        entries += getString(R.string.calibre_lib_server) to { promptAddress() }
        if (libraries.size > 1) entries += getString(R.string.calibre_lib_choose_library) to { chooseLibrary() }
        if (library != null) entries += getString(R.string.calibre_lib_reload) to {
            books.clear()
            gone.clear()
            covers?.forgetMisses()
            reload()
        }
        val coversOn = covers != null
        val coversLabel = getString(R.string.setting_row, getString(R.string.calibre_lib_covers), getString(if (coversOn) R.string.on else R.string.off))
        entries += coversLabel to {
            sp.edit().putBoolean(KEY_COVERS, !coversOn).apply()
            setCovers(!coversOn)
        }
        if (sp.contains(KEY_PASSWORD)) entries += getString(R.string.calibre_lib_sign_out) to {
            sp.edit().remove(KEY_USER).remove(KEY_PASSWORD).apply()
            client?.username = null
            client?.password = null
        }
        AlertDialog.Builder(this)
            .setItems(entries.map { it.first }.toTypedArray()) { _, i -> entries[i].second() }
            .show()
    }

    private fun chooseLibrary() {
        AlertDialog.Builder(this)
            .setTitle(R.string.calibre_lib_choose_library)
            .setSingleChoiceItems(libraries.map { it.name }.toTypedArray(), libraries.indexOfFirst { it.id == library?.id }) { dialog, i ->
                dialog.dismiss()
                switchLibrary(libraries[i])
            }
            .show()
    }

    private fun framed(view: View) = android.widget.FrameLayout(this).apply {
        val pad = (24 * resources.displayMetrics.density).toInt()
        setPaddingRelative(pad, pad / 2, pad, 0)
        addView(view)
    }

    // ---- Finding servers on the network (DNS-SD) -------------------------------------------------

    /**
     * Calibre advertises its content server as "_calibre._tcp" with a TXT "path" (normally /opds;
     * anything before that is the URL prefix). Listens for [DISCOVERY_MS], resolving one service at a
     * time (older Android versions refuse parallel resolves), then shows what was found.
     */
    private fun discover() {
        stopDiscovery()
        val nsd = getSystemService(NsdManager::class.java) ?: return promptAddress(R.string.calibre_lib_none_found)
        val found = LinkedHashMap<String, String>() // address -> name
        val queue = ArrayDeque<NsdServiceInfo>()
        var resolving = false

        fun resolveNext() {
            if (resolving || isDestroyed) return
            val info = queue.removeFirstOrNull() ?: return
            resolving = true
            @Suppress("DEPRECATION") // the replacement (registerServiceInfoCallback) needs Android 14
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                    main.post { resolving = false; resolveNext() }
                }

                override fun onServiceResolved(si: NsdServiceInfo) {
                    val base = baseOf(si)
                    main.post {
                        if (base != null) found[base] = si.serviceName
                        resolving = false
                        resolveNext()
                    }
                }
            })
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                main.post { queue.addLast(info); resolveNext() }
            }
        }
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            discovery = listener
        } catch (_: Exception) {
            return promptAddress(R.string.calibre_lib_none_found)
        }
        setStatus(getString(R.string.calibre_lib_finding), null)
        main.postDelayed({
            stopDiscovery()
            showInfo()
            showFound(found)
        }, DISCOVERY_MS)
    }

    private fun stopDiscovery() {
        val listener = discovery ?: return
        discovery = null
        try {
            getSystemService(NsdManager::class.java)?.stopServiceDiscovery(listener)
        } catch (_: Exception) {
            // Discovery never started or already stopped.
        }
    }

    private fun baseOf(si: NsdServiceInfo): String? {
        val host: InetAddress = if (Build.VERSION.SDK_INT >= 34) {
            si.hostAddresses.firstOrNull { it is Inet4Address } ?: si.hostAddresses.firstOrNull()
        } else {
            @Suppress("DEPRECATION") si.host
        } ?: return null
        val ip = host.hostAddress ?: return null
        val hostPart = if (host is Inet4Address) ip else "[${ip.substringBefore('%')}]"
        val path = si.attributes["path"]?.toString(Charsets.UTF_8) ?: ""
        val prefix = path.removeSuffix("/opds").trimEnd('/')
        return CalibreClient.parseAddress("http://$hostPart:${si.port}$prefix")
    }

    private fun showFound(found: Map<String, String>) {
        if (isDestroyed) return
        if (found.isEmpty()) return promptAddress(R.string.calibre_lib_none_found)
        val bases = found.keys.toList()
        val labels = bases.map { getString(R.string.calibre_lib_found_item, found[it], CalibreClient.displayAddress(it)) }
        AlertDialog.Builder(this)
            .setTitle(R.string.calibre_lib_found_title)
            .setItems(labels.toTypedArray()) { _, i -> connect(bases[i]) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    // ---- Keys ------------------------------------------------------------------------------------

    private fun pageStep(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> 1
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> -1
        KeyEvent.KEYCODE_VOLUME_DOWN -> if (prefs.volumeKeysTurnPages) 1 else 0
        KeyEvent.KEYCODE_VOLUME_UP -> if (prefs.volumeKeysTurnPages) -1 else 0
        else -> 0
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val step = pageStep(keyCode)
        if (step == 0) return super.onKeyDown(keyCode, event)
        turn(step)
        return true
    }

    // Consuming the key-up too keeps the system volume panel from appearing.
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        pageStep(keyCode) != 0 || super.onKeyUp(keyCode, event)

    // ---- Small helpers ---------------------------------------------------------------------------

    /** Posts [block] unless the activity is gone or a newer list was asked for since. */
    private fun onMain(gen: Int, block: () -> Unit) {
        main.post { if (!isDestroyed && gen == generation) block() }
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)

    private fun number(n: Int) = NumberFormat.getIntegerInstance(resources.configuration.locales[0]).format(n)
}
