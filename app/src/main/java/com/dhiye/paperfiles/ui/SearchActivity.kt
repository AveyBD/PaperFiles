package com.dhiye.paperfiles.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import com.dhiye.paperfiles.R
import com.dhiye.paperfiles.fs.FileItem
import com.dhiye.paperfiles.fs.FileSearch
import com.dhiye.paperfiles.fs.FileTypes
import com.dhiye.paperfiles.util.Locales
import com.dhiye.paperfiles.util.Prefs
import java.io.File
import java.text.NumberFormat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finds files and folders by name under the folder the user was in. Finishes with [RESULT_PATH]
 * and [RESULT_IS_DIR] when a result is tapped; the main screen opens it.
 *
 * E-ink: the list is drawn once, when the walk is done. A search that takes longer than
 * [PROGRESS_DELAY_MS] shows a plain counter instead, changed at most once per [PROGRESS_MS].
 */
class SearchActivity : Activity(), SearchListView.Listener {

    private lateinit var prefs: Prefs
    private lateinit var root: File
    private lateinit var list: SearchListView
    private lateinit var titleView: TextView
    private lateinit var progress: TextView
    private lateinit var note: TextView
    private lateinit var pageText: TextView

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var scan: FileSearch.Scan? = null

    private var query = ""
    private var hits: List<FileSearch.Hit> = emptyList()
    private var restorePage = 0

    // Progress of the running search, read by [ticker] on the main thread.
    private var searching = false
    private val found = AtomicInteger()
    private var shownCount = -1
    private val ticker = object : Runnable {
        override fun run() {
            if (!searching) return
            val n = found.get()
            if (n != shownCount) { // the same text again would still cost a refresh
                shownCount = n
                progress.text = resources.getQuantityString(R.plurals.search_progress, n, number(n))
            }
            if (progress.visibility != View.VISIBLE) {
                progress.visibility = View.VISIBLE
                note.visibility = View.GONE
                pageText.text = ""
            }
            main.postDelayed(this, PROGRESS_MS)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Locales.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dir = intent.getStringExtra(EXTRA_DIR) ?: return finish()
        root = File(dir)
        setContentView(R.layout.activity_search)
        prefs = Prefs(this)
        list = findViewById(R.id.list)
        titleView = findViewById(R.id.title)
        progress = findViewById(R.id.progress)
        note = findViewById(R.id.note)
        pageText = findViewById(R.id.page_text)
        list.listener = this
        list.textSizeLevel = prefs.textSize

        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_search).setOnClickListener { promptQuery() }
        titleView.setOnClickListener { promptQuery() }
        findViewById<View>(R.id.btn_prev).setOnClickListener { list.prevPage() }
        findViewById<View>(R.id.btn_next).setOnClickListener { list.nextPage() }

        val saved = savedInstanceState?.getString(STATE_QUERY)
        if (saved.isNullOrEmpty()) {
            promptQuery()
        } else {
            restorePage = savedInstanceState.getInt(STATE_PAGE)
            search(saved)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_QUERY, query)
        outState.putInt(STATE_PAGE, list.page)
    }

    override fun onDestroy() {
        scan?.cancel() // the walk stops at its next entry
        io.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---- Query ----

    private fun promptQuery() {
        val input = EditText(this).apply {
            setSingleLine(true)
            textSize = 18f
            setHint(R.string.search_hint)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(query)
            setSelection(0, text.length)
        }
        val frame = FrameLayout(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPaddingRelative(pad, pad / 2, pad, 0)
            addView(input)
        }
        val folderName = root.name.ifEmpty { root.path }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.search_in_folder, folderName))
            .setView(frame)
            .setPositiveButton(R.string.search_action) { _, _ -> submit(input.text.toString()) }
            .setNegativeButton(R.string.action_cancel) { _, _ -> if (query.isEmpty()) finish() }
            .setOnCancelListener { if (query.isEmpty()) finish() } // back with nothing searched yet
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
        // The keyboard's own search / enter key submits too.
        input.setOnEditorActionListener { _, _, _ ->
            dialog.dismiss()
            submit(input.text.toString())
            true
        }
    }

    private fun submit(text: String) {
        val q = text.trim()
        when {
            FileSearch.terms(q).isNotEmpty() -> search(q)
            query.isEmpty() -> finish() // nothing typed on the first prompt: leave, as Cancel does
        }
    }

    // ---- Searching ----

    private fun search(q: String) {
        scan?.cancel()
        val thisScan = FileSearch.Scan().also { scan = it }
        val gen = ++generation
        query = q
        titleView.text = q
        val dir = root
        val showHidden = prefs.showHidden
        val counter = AtomicInteger().also { found.set(0) }
        searching = true
        shownCount = -1
        main.removeCallbacks(ticker)
        // Most searches end before this; then there is no "searching" screen at all.
        main.postDelayed(ticker, PROGRESS_DELAY_MS)
        io.execute {
            val result = FileSearch.search(dir, q, showHidden, thisScan) { batch ->
                val n = counter.addAndGet(batch.size)
                if (!thisScan.cancelled) found.set(n) // a stopped search must not touch the new count
            } ?: return@execute // cancelled: a newer search or the screen is gone
            // FileItem reads isDirectory; build the rows here, not on the main thread.
            val rows = result.hits.map { hit ->
                val icon = if (hit.isDir) R.drawable.ic_folder else FileTypes.iconFor(FileItem(hit.file))
                SearchListView.Row(hit.name, folderLabel(dir, hit.file), icon)
            }
            main.post { if (!isDestroyed && gen == generation) show(result, rows) }
        }
    }

    private fun show(result: FileSearch.Result, rows: List<SearchListView.Row>) {
        searching = false
        main.removeCallbacks(ticker)
        hits = result.hits
        progress.visibility = View.GONE
        note.visibility = if (result.capped) View.VISIBLE else View.GONE
        if (result.capped) note.text = getString(R.string.search_capped, number(FileSearch.LIMIT))
        list.emptyMessage = getString(R.string.search_empty, query)
        list.setRows(rows, restorePage)
        restorePage = 0
        onPageChanged(list.page, list.pageCount)
    }

    /** Where a match is, relative to the searched folder; the folder's own name for direct children. */
    private fun folderLabel(dir: File, file: File): String {
        val parent = file.parent ?: return ""
        val relative = parent.removePrefix(dir.path).trimStart('/')
        return relative.ifEmpty { dir.name.ifEmpty { dir.path } }
    }

    override fun onRowClick(index: Int) {
        val hit = hits.getOrNull(index) ?: return
        setResult(RESULT_OK, Intent().putExtra(RESULT_PATH, hit.file.path).putExtra(RESULT_IS_DIR, hit.isDir))
        finish()
    }

    override fun onPageChanged(page: Int, pageCount: Int) {
        if (progress.visibility != View.VISIBLE) pageText.text = getString(R.string.page_indicator, page + 1, pageCount)
    }

    // ---- Keys (the same as StorageActivity) ----

    private fun pageStep(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> 1
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> -1
        KeyEvent.KEYCODE_VOLUME_DOWN -> if (prefs.volumeKeysTurnPages) 1 else 0
        KeyEvent.KEYCODE_VOLUME_UP -> if (prefs.volumeKeysTurnPages) -1 else 0
        else -> 0
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (pageStep(keyCode)) {
            1 -> list.nextPage()
            -1 -> list.prevPage()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    // Consuming the key-up too keeps the system volume panel from appearing.
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        pageStep(keyCode) != 0 || super.onKeyUp(keyCode, event)

    private fun number(n: Int) = NumberFormat.getIntegerInstance(resources.configuration.locales[0]).format(n)

    companion object {
        /** Absolute path of the folder to search under. */
        const val EXTRA_DIR = "dir"

        /** Set on RESULT_OK: absolute path of the tapped file or folder. */
        const val RESULT_PATH = "path"

        /** Set on RESULT_OK: true if [RESULT_PATH] is a folder. */
        const val RESULT_IS_DIR = "is_dir"

        private const val STATE_QUERY = "query"
        private const val STATE_PAGE = "page"
        private const val PROGRESS_DELAY_MS = 500L
        private const val PROGRESS_MS = 1000L
    }
}
