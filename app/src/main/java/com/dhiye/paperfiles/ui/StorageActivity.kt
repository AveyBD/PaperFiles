package com.dhiye.paperfiles.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import android.text.format.Formatter
import android.view.KeyEvent
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import com.dhiye.paperfiles.R
import com.dhiye.paperfiles.fs.DiskUsage
import com.dhiye.paperfiles.fs.UsageNode
import com.dhiye.paperfiles.util.Locales
import com.dhiye.paperfiles.util.Prefs
import java.io.File
import java.text.NumberFormat
import java.util.concurrent.Executors

/**
 * "What takes the space": one volume measured once in the background, then browsed folder by
 * folder, largest first. Drilling down is instant because the whole tree is already in memory.
 * Finishes with [RESULT_DIR] when the user asks to open the folder in the file manager.
 */
class StorageActivity : Activity(), UsageListView.Listener {

    private class Root(val dir: File, val label: String)

    private lateinit var prefs: Prefs
    private lateinit var list: UsageListView
    private lateinit var titleView: TextView
    private lateinit var summary: TextView
    private lateinit var barUsed: View
    private lateinit var barFree: View
    private lateinit var scanPanel: View
    private lateinit var scanCount: TextView
    private lateinit var note: View
    private lateinit var pageText: TextView

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var scan: DiskUsage.Scan? = null

    private lateinit var roots: List<Root>
    private lateinit var root: Root
    private var node: UsageNode? = null          // the folder on screen; null while measuring
    private var rowNodes: List<UsageNode?> = emptyList() // what each row stands for (null: a summary row)
    private var used = 0L                        // StatFs "used" of the volume
    private val pageByPath = HashMap<String, Int>()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Locales.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!hasStorageAccess()) return finish()
        setContentView(R.layout.activity_storage)
        prefs = Prefs(this)
        list = findViewById(R.id.list)
        titleView = findViewById(R.id.title)
        summary = findViewById(R.id.summary)
        barUsed = findViewById(R.id.bar_used)
        barFree = findViewById(R.id.bar_free)
        scanPanel = findViewById(R.id.scan_panel)
        scanCount = findViewById(R.id.scan_count)
        note = findViewById(R.id.note)
        pageText = findViewById(R.id.page_text)
        titleView.setSingleLine(true) // ellipsize="start" needs single-line mode
        list.listener = this
        list.textSizeLevel = prefs.textSize
        list.emptyMessage = getString(R.string.storage_empty)

        roots = findRoots()
        val start = intent.getStringExtra(EXTRA_DIR)
        val startRoot = start?.let { path -> roots.firstOrNull { isUnder(path, it.dir.path) } }

        findViewById<View>(R.id.btn_back).setOnClickListener { handleBack() }
        findViewById<View>(R.id.btn_prev).setOnClickListener { list.prevPage() }
        findViewById<View>(R.id.btn_next).setOnClickListener { list.nextPage() }
        findViewById<View>(R.id.btn_rescan).setOnClickListener { measure(root, node?.path, fresh = true) }
        findViewById<View>(R.id.btn_open).setOnClickListener {
            setResult(RESULT_OK, Intent().putExtra(RESULT_DIR, node?.path ?: root.dir.path))
            finish()
        }
        findViewById<ImageButton>(R.id.btn_volume).apply {
            visibility = if (roots.size > 1) View.VISIBLE else View.GONE
            setOnClickListener { chooseVolume() }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            // The manifest opts in to predictive back, so Android 13+ never calls onBackPressed().
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                handleBack()
            }
        }
        measure(startRoot ?: roots[0], start.takeIf { startRoot != null })
    }

    override fun onDestroy() {
        scan?.cancel() // the walk stops at its next folder
        io.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---- Measuring ----

    /**
     * Shows [target]: the summary first, then the cached tree or a fresh walk. [focus] is the
     * folder to open once the tree is ready (the one the user came from, or was looking at).
     */
    private fun measure(target: Root, focus: String?, fresh: Boolean = false) {
        scan?.cancel()
        val thisScan = DiskUsage.Scan().also { scan = it }
        val gen = ++generation
        if (!::root.isInitialized || target !== root) pageByPath.clear()
        root = target
        val path = target.dir.path
        io.execute {
            val stat = runCatching { StatFs(path) }.getOrNull()
            val total = stat?.totalBytes ?: 0L
            val free = stat?.availableBytes ?: 0L
            if (fresh) DiskUsage.forget(path)
            val cached = DiskUsage.cached(path)
            onMain(gen) {
                showSummary(total, free)
                if (cached != null) showTree(cached, focus) else showScanning()
            }
            if (cached != null) return@execute
            // Each text change is an e-ink refresh, so the counter moves at most every 2 seconds.
            var last = SystemClock.uptimeMillis()
            val tree = DiskUsage.measure(target.dir, thisScan) { files ->
                val now = SystemClock.uptimeMillis()
                if (now - last >= PROGRESS_MS) {
                    last = now
                    onMain(gen) { scanCount.text = filesSoFar(files) }
                }
            } ?: return@execute // cancelled
            DiskUsage.remember(tree)
            onMain(gen) { showTree(tree, focus) }
        }
    }

    private fun showSummary(total: Long, free: Long) {
        used = (total - free).coerceAtLeast(0)
        summary.text = getString(R.string.storage_summary, size(used), size(total), size(free))
        // Weights in KiB keep the floats precise enough for multi-terabyte drives.
        (barUsed.layoutParams as LinearLayout.LayoutParams).weight = (used / 1024).toFloat()
        (barFree.layoutParams as LinearLayout.LayoutParams).weight = if (total > 0) (free / 1024).toFloat() else 1f
        barUsed.requestLayout()
    }

    /** One static message and a slow counter; the list stays hidden until the walk is done. */
    private fun showScanning() {
        node = null
        titleView.text = root.label
        scanCount.text = filesSoFar(0)
        scanPanel.visibility = View.VISIBLE
        note.visibility = View.GONE
        pageText.text = ""
    }

    private fun showTree(tree: UsageNode, focus: String?) {
        scanPanel.visibility = View.GONE
        node = null // a new tree: nothing of the old one to remember a page for
        show(focus?.let { tree.find(it) } ?: tree, 0)
    }

    // ---- Browsing the tree ----

    private fun show(folder: UsageNode, page: Int) {
        node?.let { pageByPath[it.path] = list.page }
        node = folder
        val entries = ArrayList<Pair<UsageListView.Row, UsageNode?>>()
        for (child in folder.children) {
            val icon = if (child.isDir) R.drawable.ic_folder else R.drawable.ic_file
            entries += UsageListView.Row(child.name, child.size, icon, child.isDir) to child
        }
        if (folder.otherCount > 0) {
            val label = resources.getQuantityString(R.plurals.storage_other_files, folder.otherCount, number(folder.otherCount))
            entries += UsageListView.Row(label, folder.otherSize, R.drawable.ic_file, false) to null
        }
        // Android 11+ hides Android/data and Android/obb even from all-files access, so at the
        // top level the part we could not walk is shown as one row instead of going missing.
        val atTop = folder.parent == null
        val unmeasured = used - folder.size
        val showGap = atTop && unmeasured > maxOf(GAP_MIN_BYTES, used / 50)
        if (showGap) {
            entries += UsageListView.Row(getString(R.string.storage_system_apps), unmeasured, R.drawable.ic_storage, false) to null
        }
        entries.sortByDescending { it.first.bytes }
        rowNodes = entries.map { it.second }
        note.visibility = if (showGap) View.VISIBLE else View.GONE
        titleView.text = title(folder)
        list.setRows(entries.map { it.first }, if (showGap) used else folder.size, page)
    }

    private fun title(folder: UsageNode): String {
        val relative = folder.path.removePrefix(root.dir.path).trimStart('/')
        return if (relative.isEmpty()) root.label else "${root.label}/$relative"
    }

    private fun goUp(): Boolean {
        val parent = node?.parent ?: return false
        show(parent, pageByPath[parent.path] ?: 0)
        return true
    }

    private fun handleBack() {
        if (!goUp()) finish()
    }

    // Still the back path on Android 12 and older; newer versions use the callback in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() = handleBack()

    override fun onRowClick(index: Int) {
        val child = rowNodes.getOrNull(index) ?: return
        if (child.isDir) show(child, 0) // going down starts at the first page
    }

    override fun onPageChanged(page: Int, pageCount: Int) {
        if (scanPanel.visibility != View.VISIBLE) pageText.text = getString(R.string.page_indicator, page + 1, pageCount)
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

    // ---- Volumes and permission (the same rules as MainActivity) ----

    private fun chooseVolume() {
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_storage)
            .setItems(roots.map { it.label }.toTypedArray()) { _, i -> measure(roots[i], null) }
            .show()
    }

    /** Internal storage first, then every mounted SD card and USB drive. */
    private fun findRoots(): List<Root> {
        val found = ArrayList<Root>()
        if (Build.VERSION.SDK_INT >= 30) {
            for (volume in getSystemService(StorageManager::class.java).storageVolumes) {
                val dir = volume.directory ?: continue // null while not mounted
                val label = if (volume.isPrimary) getString(R.string.storage_internal)
                else volume.getDescription(this) ?: getString(R.string.storage_external)
                found += Root(dir, label)
            }
        }
        if (found.isEmpty()) found += legacyRoots()
        return found
    }

    @Suppress("DEPRECATION") // getExternalStorageDirectory is only the last-resort fallback
    private fun legacyRoots(): List<Root> {
        val dirs = getExternalFilesDirs(null).filterNotNull()
            .map { File(it.path.substringBefore("/Android/")) }
            .distinctBy { it.path }
            .ifEmpty { listOf(Environment.getExternalStorageDirectory()) }
        return dirs.mapIndexed { i, dir ->
            Root(dir, getString(if (i == 0) R.string.storage_internal else R.string.storage_external))
        }
    }

    private fun isUnder(path: String, dir: String) = path == dir || path.startsWith("$dir/")

    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    // ---- Small helpers ----

    /** Posts [block] unless the activity is gone or a newer measurement has started since. */
    private fun onMain(gen: Int, block: () -> Unit) {
        main.post { if (!isDestroyed && gen == generation) block() }
    }

    private fun size(bytes: Long) = Formatter.formatFileSize(this, bytes)

    private fun number(n: Int) = NumberFormat.getIntegerInstance(resources.configuration.locales[0]).format(n)

    private fun filesSoFar(n: Int) = resources.getQuantityString(R.plurals.storage_files_so_far, n, number(n))

    companion object {
        /** Optional: absolute path of the folder the user is in; the screen opens there. */
        const val EXTRA_DIR = "dir"

        /** Set on RESULT_OK: the folder the user asked to open. */
        const val RESULT_DIR = "dir"

        private const val PROGRESS_MS = 2000L
        private const val GAP_MIN_BYTES = 64L * 1024 * 1024
    }
}
