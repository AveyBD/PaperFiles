package com.dhiye.paperfiles.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import com.dhiye.paperfiles.R
import com.dhiye.paperfiles.fs.FileItem
import com.dhiye.paperfiles.fs.FileTypes
import com.dhiye.paperfiles.util.Locales
import com.dhiye.paperfiles.util.PlaceLists
import com.dhiye.paperfiles.util.Places
import com.dhiye.paperfiles.util.Prefs
import java.io.File
import java.util.concurrent.Executors

/**
 * Bookmarked folders (and files) and recently opened files on one paged screen.
 * Finishes with [RESULT_PATH] and [RESULT_IS_DIR] when the user picks an entry; the main screen
 * then opens the folder, or goes to the file's folder and opens the file.
 *
 * Entries that cannot be found are shown struck out, not dropped: an SD card may come back.
 */
class PlacesActivity : Activity(), PlacesListView.Listener {

    private enum class Section { BOOKMARK, RECENT }

    /** What a list row stands for; null rows are headers and notes. */
    private class Entry(val path: String, val section: Section, val exists: Boolean, val isDir: Boolean) {
        val name: String get() = File(path).name.ifEmpty { path }
    }

    private lateinit var prefs: Prefs
    private lateinit var places: Places
    private lateinit var list: PlacesListView
    private lateinit var pageText: TextView
    private lateinit var btnStar: ImageButton

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var dir: String? = null
    private var rowEntries: List<Entry?> = emptyList()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Locales.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_places)
        prefs = Prefs(this)
        places = Places(this)
        list = findViewById(R.id.list)
        pageText = findViewById(R.id.page_text)
        btnStar = findViewById(R.id.btn_star)
        list.listener = this
        list.textSizeLevel = prefs.textSize
        list.emptyMessage = getString(R.string.places_empty)

        dir = intent.getStringExtra(EXTRA_DIR)?.let { PlaceLists.clean(it) }
        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_prev).setOnClickListener { list.prevPage() }
        findViewById<View>(R.id.btn_next).setOnClickListener { list.nextPage() }
        findViewById<View>(R.id.btn_more).setOnClickListener { showMore() }
        if (dir != null) {
            btnStar.visibility = View.VISIBLE
            btnStar.setOnClickListener { toggleStar() }
            syncStar()
        }
        load(0)
    }

    override fun onDestroy() {
        io.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---- Loading ----

    /**
     * Reads both lists (cheap, in memory) and checks on the background thread which paths still
     * exist. The list stays as it was until the answer is back, so a change costs one redraw.
     */
    private fun load(page: Int) {
        val gen = ++generation
        val bookmarks = places.bookmarks()
        val recents = places.recents()
        io.execute {
            val internal = internalRoot()
            val rows = ArrayList<PlacesListView.Row>()
            val entries = ArrayList<Entry?>()
            if (bookmarks.isNotEmpty() || recents.isNotEmpty()) {
                rows += PlacesListView.Row(PlacesListView.Kind.HEADER, getString(R.string.places_bookmarks), null, R.drawable.ic_star)
                entries += null
                if (bookmarks.isEmpty()) {
                    rows += PlacesListView.Row(PlacesListView.Kind.NOTE, getString(R.string.places_no_bookmarks), null, 0)
                    entries += null
                }
                for (path in bookmarks) addEntry(path, Section.BOOKMARK, internal, rows, entries)
            }
            if (recents.isNotEmpty()) {
                rows += PlacesListView.Row(PlacesListView.Kind.HEADER, getString(R.string.places_recent), null, R.drawable.ic_recent)
                entries += null
                for (path in recents) addEntry(path, Section.RECENT, internal, rows, entries)
            }
            main.post {
                if (isDestroyed || gen != generation) return@post
                rowEntries = entries
                list.setRows(rows, page)
            }
        }
    }

    /** Background thread: one stat per entry. */
    private fun addEntry(
        path: String, section: Section, internal: String?,
        rows: MutableList<PlacesListView.Row>, entries: MutableList<Entry?>,
    ) {
        val item = FileItem(File(path))
        val exists = item.file.exists()
        val entry = Entry(path, section, exists, item.isDir)
        val title = if (path == internal) getString(R.string.storage_internal) else entry.name
        val parent = item.file.parent?.let { shown(it, internal) }
        val detail = when {
            path == internal -> null
            exists -> parent
            else -> getString(R.string.places_missing_detail, parent ?: path)
        }
        // A missing entry's type is unknown; a name without an extension is most likely a folder.
        val icon = if (!exists && item.ext.isEmpty()) R.drawable.ic_folder else FileTypes.iconFor(item)
        rows += PlacesListView.Row(PlacesListView.Kind.ENTRY, title, detail, icon, missing = !exists)
        entries += entry
    }

    /** "/storage/emulated/0/Books" -> "Internal storage/Books": the long prefix says nothing. */
    private fun shown(path: String, internal: String?): String = when {
        internal == null -> path
        path == internal -> getString(R.string.storage_internal)
        PlaceLists.isUnder(path, internal) -> getString(R.string.storage_internal) + path.substring(internal.length)
        else -> path
    }

    @Suppress("DEPRECATION") // only used to shorten how paths are shown
    private fun internalRoot(): String? =
        runCatching { PlaceLists.clean(Environment.getExternalStorageDirectory().path) }.getOrNull()

    // ---- The star ----

    private fun toggleStar() {
        val d = dir ?: return
        if (places.isBookmarked(d)) places.removeBookmark(d) else places.addBookmark(d)
        syncStar()
        load(list.page)
    }

    /** Bookmarked: ink square with a paper star. Not bookmarked: the plain ink outline. */
    private fun syncStar() {
        val on = dir?.let { places.isBookmarked(it) } == true
        btnStar.setBackgroundColor(getColor(if (on) R.color.ink else R.color.paper))
        btnStar.imageTintList = ColorStateList.valueOf(getColor(if (on) R.color.paper else R.color.ink))
        btnStar.contentDescription = getString(if (on) R.string.places_unbookmark_folder else R.string.places_bookmark_folder)
    }

    // ---- Rows ----

    override fun onRowClick(index: Int) {
        val entry = rowEntries.getOrNull(index) ?: return
        if (!entry.exists) return askRemoveMissing(entry)
        setResult(RESULT_OK, Intent().putExtra(RESULT_PATH, entry.path).putExtra(RESULT_IS_DIR, entry.isDir))
        finish()
    }

    override fun onRowLongClick(index: Int) {
        val entry = rowEntries.getOrNull(index) ?: return
        val actions = ArrayList<Pair<CharSequence, () -> Unit>>()
        when (entry.section) {
            Section.BOOKMARK -> actions += getString(R.string.places_remove_bookmark) to { remove(entry) }
            Section.RECENT -> {
                if (!places.isBookmarked(entry.path)) {
                    actions += getString(R.string.places_add_bookmark) to {
                        places.addBookmark(entry.path)
                        syncStar()
                        load(list.page)
                    }
                }
                actions += getString(R.string.places_remove_recent) to { remove(entry) }
            }
        }
        menu(entry.name, actions)
    }

    private fun askRemoveMissing(entry: Entry) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.places_missing_message, entry.name))
            .setPositiveButton(R.string.places_remove) { _, _ -> remove(entry) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun remove(entry: Entry) {
        when (entry.section) {
            Section.BOOKMARK -> places.removeBookmark(entry.path)
            Section.RECENT -> places.removeRecent(entry.path)
        }
        syncStar()
        load(list.page)
    }

    private fun showMore() {
        menu(null, listOf<Pair<CharSequence, () -> Unit>>(
            getString(R.string.places_clear_recent) to {
                places.clearRecents()
                load(list.page)
            },
        ))
    }

    /** A plain list dialog; each entry runs its action when tapped. */
    private fun menu(title: CharSequence?, entries: List<Pair<CharSequence, () -> Unit>>) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(entries.map { it.first }.toTypedArray()) { _, i -> entries[i].second() }
            .show()
    }

    // ---- Paging ----

    override fun onPageChanged(page: Int, pageCount: Int) {
        pageText.text = getString(R.string.page_indicator, page + 1, pageCount)
    }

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

    companion object {
        /** Optional: absolute path of the folder the user came from; the star bookmarks it. */
        const val EXTRA_DIR = "dir"

        /** Set on RESULT_OK: absolute path of the picked entry. */
        const val RESULT_PATH = "path"

        /** Set on RESULT_OK: true when the picked entry is a folder. */
        const val RESULT_IS_DIR = "is_dir"
    }
}
