package com.dhiye.paperfiles.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.format.Formatter
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import com.dhiye.paperfiles.R
import com.dhiye.paperfiles.eink.Eink
import com.dhiye.paperfiles.fs.Archives
import com.dhiye.paperfiles.fs.FileItem
import com.dhiye.paperfiles.fs.FileOps
import com.dhiye.paperfiles.fs.FileShareProvider
import com.dhiye.paperfiles.fs.FileTypes
import com.dhiye.paperfiles.fs.SortBy
import com.dhiye.paperfiles.fs.Thumbnails
import com.dhiye.paperfiles.fs.Sorting
import com.dhiye.paperfiles.util.Locales
import com.dhiye.paperfiles.util.Places
import com.dhiye.paperfiles.util.Prefs
import java.io.File
import java.nio.file.Files
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/** The only screen: top bar, paged file list, action bar, pager bar, and every dialog. */
class MainActivity : Activity(), PagedListView.Listener {

    private class Root(val dir: File, val label: String)

    private lateinit var prefs: Prefs
    private val places by lazy { Places(this) }

    /** A file picked in Search or Places: shown and opened once its folder has loaded. */
    private var reveal: File? = null
    private lateinit var list: PagedListView
    private lateinit var titleView: TextView
    private lateinit var btnUp: ImageButton
    private lateinit var btnSort: ImageButton
    private lateinit var btnMore: ImageButton
    private lateinit var pageText: TextView
    private lateinit var permissionPanel: View
    private lateinit var actionRule: View
    private lateinit var actionBarView: View
    private lateinit var actionText: TextView
    private lateinit var actCopy: View
    private lateinit var actCut: View
    private lateinit var actRename: View
    private lateinit var actDelete: View
    private lateinit var actPaste: View
    private lateinit var actCancel: View
    private lateinit var actMore: View

    /** All file system work runs here, one job at a time; results come back through [main]. */
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0

    private lateinit var roots: List<Root>
    private lateinit var currentRoot: Root
    private lateinit var currentDir: File
    private var items: List<FileItem> = emptyList()
    private var loaded = false
    private val pageByPath = HashMap<String, Int>()
    /** The last folder listing, to tell on resume whether it changed. Only used on the [io] thread. */
    private var listed: Stamp? = null
    /** An APK waiting for the "install unknown apps" setting; installed when the user comes back. */
    private var pendingInstall: File? = null

    private var selecting = false
    private var stickySelection = false // entered from the menu: stays open while empty
    private val selected = HashSet<File>()
    private var clipboard: List<File> = emptyList()
    private var clipboardIsMove = false

    // Used to tell real page turns apart from page changes caused by a new list or a resize.
    private var pagedItems: List<FileItem>? = null
    private var lastPage = 0
    private var lastPageCount = 0
    private var pageTurns = 0

    /** An SD card or USB drive was inserted or removed. */
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refreshRoots()
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Locales.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        bindViews()

        roots = findRoots()
        val saved = savedInstanceState?.getString(KEY_DIR)?.let { File(it) }
        val savedRoot = saved?.let { rootOf(it) }
        currentRoot = savedRoot ?: roots[0]
        currentDir = saved?.takeIf { savedRoot != null } ?: currentRoot.dir

        list.listener = this
        list.isItemSelected = { it.file in selected }
        list.textSizeLevel = prefs.textSize
        applyThumbnails()

        if (Build.VERSION.SDK_INT >= 33) {
            // The manifest opts in to predictive back, so Android 13+ delivers back here
            // and never calls onBackPressed().
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                handleBack()
            }
        }
        syncUi()
    }

    private fun bindViews() {
        list = findViewById(R.id.list)
        titleView = findViewById(R.id.title)
        btnUp = findViewById(R.id.btn_up)
        btnSort = findViewById(R.id.btn_sort)
        btnMore = findViewById(R.id.btn_more)
        pageText = findViewById(R.id.page_text)
        permissionPanel = findViewById(R.id.permission_panel)
        actionRule = findViewById(R.id.action_rule)
        actionBarView = findViewById(R.id.action_bar)
        actionText = findViewById(R.id.action_text)
        actCopy = findViewById(R.id.act_copy)
        actCut = findViewById(R.id.act_cut)
        actRename = findViewById(R.id.act_rename)
        actDelete = findViewById(R.id.act_delete)
        actPaste = findViewById(R.id.act_paste)
        actCancel = findViewById(R.id.act_cancel)
        actMore = findViewById(R.id.act_more)

        // ellipsize="start" (keep the end of a long path visible) needs single-line mode.
        titleView.setSingleLine(true)

        btnUp.setOnClickListener { if (selecting) exitSelection() else if (!goUp() && roots.size > 1) chooseStorage() }
        btnSort.setOnClickListener { if (selecting) selectAll() else showSortDialog() }
        btnMore.setOnClickListener { showMoreMenu() }
        findViewById<View>(R.id.btn_prev).setOnClickListener { list.prevPage() }
        findViewById<View>(R.id.btn_next).setOnClickListener { list.nextPage() }
        pageText.setOnClickListener { showJump() }
        findViewById<View>(R.id.btn_grant).setOnClickListener { requestStorageAccess() }
        actCopy.setOnClickListener { toClipboard(move = false) }
        actCut.setOnClickListener { toClipboard(move = true) }
        actRename.setOnClickListener { renameSelected() }
        actDelete.setOnClickListener { confirmDelete() }
        actPaste.setOnClickListener { paste() }
        actCancel.setOnClickListener { clipboard = emptyList(); syncUi() }
        actMore.setOnClickListener { showSelectionMenu() }
    }

    override fun onResume() {
        super.onResume()
        // The user may have just come back from the system permission screen.
        val granted = hasStorageAccess()
        list.visibility = if (granted) View.VISIBLE else View.GONE
        permissionPanel.visibility = if (granted) View.GONE else View.VISIBLE
        if (granted && !loaded) {
            loaded = true
            openFolder(currentDir)
        } else if (granted) {
            reloadIfChanged() // another app may have added, removed or renamed files here
        }
        pendingInstall?.let { file ->
            pendingInstall = null
            if (packageManager.canRequestPackageInstalls()) install(file)
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(volumeReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(volumeReceiver, filter)
        refreshRoots() // a card may have been swapped while we were in the background
    }

    override fun onStop() {
        unregisterReceiver(volumeReceiver)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DIR, currentDir.path)
    }

    override fun onDestroy() {
        // shutdown(), not shutdownNow(): interrupting a copy half way would leave a broken file.
        io.shutdown()
        list.thumbnails = null // stops the cover worker
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---- Storage roots and permission ----

    /** Internal storage first, then every mounted SD card and USB drive. */
    private fun findRoots(): List<Root> {
        val found = ArrayList<Root>()
        if (Build.VERSION.SDK_INT >= 30) {
            // The system knows each volume's real name ("SD card", "SanDisk USB drive").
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
        // getExternalFilesDirs gives ".../Android/data/<pkg>/files" on every mounted volume.
        val dirs = getExternalFilesDirs(null).filterNotNull()
            .map { File(it.path.substringBefore("/Android/")) }
            .distinctBy { it.path }
            .ifEmpty { listOf(Environment.getExternalStorageDirectory()) }
        return dirs.mapIndexed { i, dir ->
            Root(dir, getString(if (i == 0) R.string.storage_internal else R.string.storage_external))
        }
    }

    /** Re-reads the volume list; if the volume we were browsing is gone, falls back to the first one. */
    private fun refreshRoots() {
        val fresh = findRoots()
        if (fresh.map { it.dir.path } == roots.map { it.dir.path }) return
        roots = fresh
        val root = rootOf(currentDir)
        if (root != null) {
            currentRoot = root
        } else {
            currentRoot = roots[0]
            clearSelection()
            if (loaded) openFolder(currentRoot.dir) else currentDir = currentRoot.dir
        }
    }

    /** Pure string check, so it is safe on the main thread. */
    private fun isUnder(file: File, dir: File) = file.path == dir.path || file.path.startsWith(dir.path + "/")

    private fun rootOf(file: File): Root? = roots.firstOrNull { isUnder(file, it.dir) }

    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT < 30) {
            val perms = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            requestPermissions(perms, REQUEST_STORAGE)
            return
        }
        try {
            val uri = Uri.fromParts("package", packageName, null)
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri))
        } catch (e: ActivityNotFoundException) {
            // Some vendor builds only offer the general "All files access" list.
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    // ---- Loading folders ----

    private fun openFolder(dir: File) = load(dir, pageByPath[dir.path] ?: 0)

    private fun reload(page: Int = list.page) = load(currentDir, page)

    /**
     * Lists [dir] in the background. No loading state is shown: the old page stays on screen
     * until the new one is ready, which saves an e-ink refresh for every fast folder.
     */
    private fun load(dir: File, page: Int) {
        val gen = ++generation
        val showHidden = prefs.showHidden
        val order = Sorting.comparator(prefs.sortBy, prefs.sortReverse)
        io.execute {
            val modified = dir.lastModified() // read first: a change during the listing then shows up later
            val files = dir.listFiles()?.filter { showHidden || !it.name.startsWith('.') }
            listed = stampOf(dir, modified, files?.map { it.name })
            val result = files?.map { FileItem(it) }?.sortedWith(order)
            onMain { if (gen == generation) show(dir, result, page) }
        }
    }

    /** A folder's date plus its visible names, as a count and an order-independent hash. */
    private data class Stamp(val path: String, val modified: Long, val count: Int, val names: Int)

    private fun stampOf(dir: File, modified: Long, names: List<String>?) =
        Stamp(dir.path, modified, names?.size ?: -1, names?.sumOf { it.hashCode() } ?: 0)

    /**
     * Back from another app: reloads the current folder only if it changed, so a plain return
     * costs no redraw. One directory read in the background; nothing runs while we are away.
     * It queues behind any load already waiting on [io], so it compares against that listing.
     */
    private fun reloadIfChanged() {
        val gen = generation
        val dir = currentDir
        val showHidden = prefs.showHidden
        io.execute {
            val before = listed
            if (before == null || before.path != dir.path) return@execute // another folder is loading
            val modified = dir.lastModified()
            val now = stampOf(dir, modified, dir.list()?.filter { showHidden || !it.startsWith('.') })
            if (now != before) onMain { if (gen == generation) reload() }
        }
    }

    private fun show(dir: File, result: List<FileItem>?, page: Int) {
        pageByPath[currentDir.path] = list.page
        if (dir.path == currentDir.path && selected.isNotEmpty()) {
            // Reloaded under an open selection: forget files another app removed or renamed.
            selected.retainAll(result.orEmpty().mapTo(HashSet()) { it.file })
            if (selected.isEmpty() && !stickySelection) selecting = false
        }
        currentDir = dir
        currentRoot = rootOf(dir) ?: currentRoot
        items = result ?: emptyList()
        list.emptyMessage = getString(if (result == null) R.string.cannot_read_folder else R.string.empty_folder)
        list.setItems(items, page)
        syncUi()
        reveal?.let { file ->
            reveal = null
            val index = items.indexOfFirst { it.file == file }
            if (index >= 0) {
                list.goToPage(index / list.rowsPerPage.coerceAtLeast(1))
                onItemClick(index)
            }
        }
    }

    private fun goUp(): Boolean {
        val parent = currentDir.parentFile
        if (parent == null || currentDir.path == currentRoot.dir.path) return false
        openFolder(parent)
        return true
    }

    private fun folderTitle(): String {
        val relative = currentDir.path.removePrefix(currentRoot.dir.path).trimStart('/')
        return if (relative.isEmpty()) currentRoot.label else "${currentRoot.label}/$relative"
    }

    private fun chooseStorage() =
        menu(getString(R.string.choose_storage), roots.map { root -> root.label to { openFolder(root.dir) } })

    // ---- List callbacks and paging ----

    override fun onItemClick(index: Int) {
        val item = items.getOrNull(index) ?: return
        when {
            selecting -> toggle(item)
            // Going down always starts at the first page; only going back up restores a page.
            item.isDir -> load(item.file, 0)
            item.ext == "apk" -> confirmInstall(item)
            else -> openFile(item)
        }
    }

    override fun onItemLongClick(index: Int) {
        val item = items.getOrNull(index) ?: return
        if (selecting) toggle(item) else enterSelection(item)
    }

    override fun onPageChanged(page: Int, pageCount: Int) {
        pageText.text = getString(R.string.page_indicator, page + 1, pageCount)
        if (items === pagedItems && pageCount == lastPageCount && page != lastPage) countPageTurn()
        pagedItems = items
        lastPage = page
        lastPageCount = pageCount
    }

    /** Tapping the page indicator: jump to a page, or to the first item with a given initial. */
    private fun showJump() {
        val count = list.pageCount
        if (count <= 1) return
        val initials = if (prefs.sortBy == SortBy.NAME) JumpIndex.initials(items) else null
        JumpDialog.show(this, list.page, count, list.rowsPerPage, initials) { list.goToPage(it) }
    }

    /** E-ink panels slowly ghost with partial refreshes; flash the screen every N page turns. */
    private fun countPageTurn() {
        val every = prefs.fullRefreshEvery
        if (every > 0 && ++pageTurns >= every) {
            pageTurns = 0
            Eink.fullRefresh(this)
        }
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

    // Still the back path on Android 12 and older; newer versions use the callback in onCreate.
    @SuppressLint("GestureBackNavigation")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() = handleBack()

    private fun handleBack() {
        when {
            selecting -> exitSelection()
            !goUp() -> finish()
        }
    }

    /** Hands [item] to another app; [chooser] always asks which one, even if a default is set. */
    private fun openFile(item: FileItem, chooser: Boolean = false) {
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(FileShareProvider.uriFor(this, item.file), FileTypes.mimeFor(item.ext))
            .addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
        // createChooser carries the URI grant over to whichever app is picked.
        val intent = if (chooser) Intent.createChooser(view, getString(R.string.open_with)) else view
        try {
            startActivity(intent)
            places.addRecent(item.file.path)
        } catch (e: ActivityNotFoundException) {
            toast(getString(R.string.no_app_to_open))
        }
    }

    private fun confirmInstall(item: FileItem) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.install_confirm, item.name))
            .setPositiveButton(R.string.action_install) { _, _ -> install(item.file) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /**
     * Hands an APK to the system installer. Android 8+ makes the installer refuse us until the
     * user allows PaperFiles to "install unknown apps", so if that is off we explain, open the
     * setting, and continue in onResume once the user comes back.
     */
    private fun install(apk: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setMessage(R.string.install_permission)
                .setPositiveButton(R.string.install_open_settings) { _, _ -> openInstallSetting(apk) }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
            return
        }
        // No FLAG_ACTIVITY_NEW_TASK: the installer then knows which app asked.
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(FileShareProvider.uriFor(this, apk), APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast(getString(R.string.no_app_to_open))
        }
    }

    private fun openInstallSetting(apk: File) {
        val page = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null))
        for (intent in listOf(page, Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))) {
            try {
                startActivity(intent)
                pendingInstall = apk
                return
            } catch (e: ActivityNotFoundException) {
                // Some vendor builds only offer the list of all apps, or nothing at all.
            }
        }
        toast(getString(R.string.install_no_setting))
    }

    // ---- Selection, clipboard and the bars ----

    private fun enterSelection(first: FileItem?) {
        selecting = true
        stickySelection = first == null
        first?.let { selected.add(it.file) }
        syncUi()
    }

    /** Clears selection state only; the caller redraws (or a reload will). */
    private fun clearSelection() {
        selecting = false
        stickySelection = false
        selected.clear()
    }

    private fun exitSelection() {
        clearSelection()
        syncUi()
    }

    private fun toggle(item: FileItem) {
        if (!selected.remove(item.file)) selected.add(item.file)
        if (selected.isEmpty() && !stickySelection) exitSelection() else syncUi()
    }

    private fun selectAll() {
        items.mapTo(selected) { it.file }
        syncUi()
    }

    private fun toClipboard(move: Boolean) {
        if (selected.isEmpty()) return
        clipboard = selected.toList()
        clipboardIsMove = move
        exitSelection()
    }

    /** Brings every bar in line with the current state, in one pass so it costs one refresh. */
    private fun syncUi() {
        val count = selected.size
        list.selectionMode = selecting
        list.refresh()
        btnUp.setImageResource(if (selecting) R.drawable.ic_close else R.drawable.ic_up)
        btnUp.contentDescription = getString(if (selecting) R.string.action_close else R.string.action_up)
        btnSort.setImageResource(if (selecting) R.drawable.ic_box_checked else R.drawable.ic_sort)
        btnSort.contentDescription = getString(if (selecting) R.string.action_select_all else R.string.action_sort)
        // INVISIBLE rather than GONE: the title keeps its width, so less of the bar redraws.
        btnMore.visibility = if (selecting) View.INVISIBLE else View.VISIBLE
        titleView.text = if (selecting) quantity(R.plurals.selected_count, count) else folderTitle()

        val pasting = !selecting && clipboard.isNotEmpty()
        val bar = if (selecting || pasting) View.VISIBLE else View.GONE
        actionRule.visibility = bar
        actionBarView.visibility = bar
        actionText.text = if (!pasting) "" else
            quantity(if (clipboardIsMove) R.plurals.clipboard_move else R.plurals.clipboard_copy, clipboard.size)
        showIf(selecting, actCopy, actCut, actDelete)
        showIf(selecting && count == 1, actRename)
        showIf(pasting, actPaste, actCancel)
        showIf(selecting && count > 0, actMore)
    }

    private fun showIf(shown: Boolean, vararg views: View) =
        views.forEach { it.visibility = if (shown) View.VISIBLE else View.GONE }

    // ---- File operations ----

    private fun paste() {
        val dest = currentDir
        val files = clipboard
        val move = clipboardIsMove
        io.execute {
            // canonicalPath can throw on a vanished volume; treat that as "not allowed".
            val intoItself = runCatching { files.any { FileOps.isInside(dest, it) } }.getOrDefault(true)
            onMain {
                if (intoItself) {
                    toast(getString(R.string.error_into_itself))
                } else {
                    clipboard = emptyList()
                    val progress = if (move) R.string.progress_moving else R.string.progress_copying
                    runBatch(progress, files) { file ->
                        if (!move) FileOps.copy(file, dest)
                        else FileOps.move(file, dest).also { ok -> if (ok) places.pathMoved(file.path, File(dest, file.name).path) }
                    }
                }
            }
        }
    }

    private fun confirmDelete() {
        val files = selected.toList()
        if (files.isEmpty()) return
        AlertDialog.Builder(this)
            .setMessage(quantity(R.plurals.confirm_delete, files.size))
            .setPositiveButton(R.string.action_delete) { _, _ ->
                clearSelection()
                runBatch(R.string.progress_deleting, files) { file ->
                    FileOps.delete(file).also { ok -> if (ok) places.pathGone(file.path) }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** Runs [op] on every file behind a progress dialog ("Copying 3 of 10…"), then reloads. */
    private fun runBatch(progressRes: Int, files: List<File>, op: (File) -> Boolean) {
        val message = { done: Int, total: Int -> getString(progressRes, done, total) }
        runJob(message(1, files.size), message) { report ->
            var failed = 0
            for ((i, file) in files.withIndex()) {
                report(i + 1, files.size)
                if (!runCatching { op(file) }.getOrDefault(false)) failed++
            }
            if (failed > 0) quantity(R.plurals.operation_failed, failed) else null
        }
    }

    /**
     * Runs [job] in the background behind a non-cancelable progress dialog, then clears the
     * selection, reloads and toasts the message [job] returns, if any. [job] may report progress
     * as often as it likes from the worker thread; the dialog text, built by [message], changes
     * at most every [PROGRESS_MS], since each update is an e-ink refresh.
     */
    private fun runJob(
        first: String,
        message: (done: Int, total: Int) -> String,
        job: (report: (done: Int, total: Int) -> Unit) -> String?,
    ) {
        val dialog = AlertDialog.Builder(this).setMessage(first).setCancelable(false).show()
        var lastUpdate = SystemClock.uptimeMillis() // only touched on the worker thread from here on
        io.execute {
            val result = job { done, total ->
                val now = SystemClock.uptimeMillis()
                if (now - lastUpdate >= PROGRESS_MS) {
                    lastUpdate = now
                    val text = message(done, total)
                    onMain { dialog.setMessage(text) }
                }
            }
            onMain {
                dialog.dismiss()
                clearSelection()
                result?.let { toast(it) }
                reload()
            }
        }
    }

    private fun renameSelected() {
        val file = selected.singleOrNull() ?: return
        val name = file.name
        // Pre-select the name without its extension, so typing replaces only that part.
        val dot = name.lastIndexOf('.')
        val isDir = items.any { it.file == file && it.isDir } // no disk access on the main thread
        val end = if (dot > 0 && !isDir) dot else name.length
        promptName(R.string.new_name, name, end) { newName ->
            if (newName != name) applyName(newName, File(file.parentFile, newName)) { target ->
                file.renameTo(target).also { ok -> if (ok) places.pathMoved(file.path, target.path) }
            }
        }
    }

    private fun newFolder() =
        promptName(R.string.folder_name, "", 0) { name -> applyName(name, File(currentDir, name)) { it.mkdir() } }

    /** Validates [name], then runs [action] on [target] in the background and reloads on success. */
    private fun applyName(name: String, target: File, action: (File) -> Boolean) {
        if (!FileOps.isValidName(name)) return toast(getString(R.string.error_invalid_name))
        io.execute {
            val error = when {
                target.exists() -> getString(R.string.error_name_exists)
                !action(target) -> quantity(R.plurals.operation_failed, 1)
                else -> null
            }
            onMain {
                if (error != null) {
                    toast(error)
                } else {
                    clearSelection()
                    reload()
                }
            }
        }
    }

    // ---- Archives and details ----

    /** The action bar's "more" button: actions that depend on what is selected. */
    private fun showSelectionMenu() {
        val chosen = items.filter { it.file in selected }
        val single = chosen.singleOrNull()
        val entries = mutableListOf<Pair<CharSequence, () -> Unit>>()
        if (single != null && !single.isDir) {
            entries += getString(R.string.open_with) to { openFile(single, chooser = true); exitSelection() }
            if (Archives.canExtract(single.name)) {
                val base = Archives.baseName(single.name)
                entries += getString(R.string.action_extract_here) to { extract(single.file, null) }
                entries += getString(R.string.action_extract_to, base) to { extract(single.file, base) }
            }
        }
        if (chosen.isNotEmpty()) entries += getString(R.string.action_compress) to { compress(chosen) }
        if (single != null) entries += getString(R.string.action_details) to { showDetails(single) }
        if (entries.isNotEmpty()) menu(null, entries)
    }

    /** Extracts into the current folder, or into a new sub-folder named [folder] (made unique). */
    private fun extract(archive: File, folder: String?) {
        val dir = currentDir
        val message = { done: Int, total: Int ->
            if (total > 0) getString(R.string.progress_extracting, done, total)
            else quantity(R.plurals.progress_extracting_files, done)
        }
        runJob(getString(R.string.progress_working), message) { report ->
            val dest = if (folder == null) dir else FileOps.uniqueTarget(dir, folder) // created by extract()
            val failed = Archives.extract(archive, dest) { done, total -> report(done, total) }
            if (failed < 0 && dest != dir) dest.delete() // only removes the folder if still empty
            when {
                failed < 0 -> getString(R.string.error_bad_archive)
                failed > 0 -> quantity(R.plurals.operation_failed, failed)
                else -> null
            }
        }
    }

    private fun compress(chosen: List<FileItem>) {
        val single = chosen.singleOrNull()
        val dir = currentDir
        val initial = when {
            single == null -> if (dir.path == currentRoot.dir.path) currentRoot.label else dir.name
            single.isDir || single.name.lastIndexOf('.') <= 0 -> single.name
            else -> single.name.substringBeforeLast('.')
        }
        promptName(R.string.zip_name, initial, initial.length) { typed ->
            val base = if (typed.endsWith(".zip", ignoreCase = true)) typed.dropLast(4).trimEnd() else typed
            if (!FileOps.isValidName(base)) return@promptName toast(getString(R.string.error_invalid_name))
            val target = File(dir, "$base.zip")
            val sources = chosen.map { it.file }
            io.execute {
                val exists = target.exists()
                onMain {
                    if (exists) return@onMain toast(getString(R.string.error_name_exists))
                    val message = { done: Int, total: Int -> getString(R.string.progress_compressing, done, total) }
                    runJob(getString(R.string.progress_working), message) { report ->
                        val ok = Archives.zip(sources, target) { done, total -> report(done, total) }
                        if (ok) null else getString(R.string.error_zip_failed)
                    }
                }
            }
        }
    }

    /** Name, path, type, size and date. A folder's size is filled in later, in one update. */
    private fun showDetails(item: FileItem) {
        val file = item.file
        val locale = resources.configuration.locales[0]
        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
        val type = if (item.isDir) getString(R.string.type_folder) else FileTypes.mimeFor(item.ext)
        fun text(size: String, modified: Long) = listOf(
            row(R.string.details_name, file.name),
            row(R.string.details_path, file.path),
            row(R.string.details_type, type),
            row(R.string.details_size, size),
            row(R.string.details_modified, dateFormat.format(Date(modified))),
        ).joinToString("\n")
        io.execute {
            val modified = file.lastModified()
            val size = if (item.isDir) getString(R.string.details_calculating)
            else Formatter.formatFileSize(this, file.length())
            onMain {
                val dialog = AlertDialog.Builder(this)
                    .setMessage(text(size, modified))
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
                if (item.isDir) io.execute {
                    val (bytes, count) = folderSize(file)
                    val total = getString(
                        R.string.details_folder_size,
                        Formatter.formatFileSize(this, bytes),
                        quantity(R.plurals.item_count, count),
                    )
                    onMain { if (dialog.isShowing) dialog.setMessage(text(total, modified)) }
                }
            }
        }
    }

    /** Total bytes and number of entries below [dir]. Never descends into symbolic links, so no loops. */
    private fun folderSize(dir: File): Pair<Long, Int> {
        var bytes = 0L
        var count = 0
        val pending = ArrayDeque<File>().apply { add(dir) }
        while (pending.isNotEmpty()) {
            for (child in pending.removeLast().listFiles() ?: continue) {
                count++
                val link = runCatching { Files.isSymbolicLink(child.toPath()) }.getOrDefault(true)
                if (link) continue
                if (child.isDirectory) pending.add(child) else bytes += child.length()
            }
        }
        return bytes to count
    }

    // ---- Dialogs ----

    private fun promptName(hintRes: Int, initial: String, selectEnd: Int, onName: (String) -> Unit) {
        val input = EditText(this).apply {
            setSingleLine(true)
            textSize = 18f
            setHint(hintRes)
            setText(initial)
            setSelection(0, selectEnd)
        }
        val frame = FrameLayout(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPaddingRelative(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setView(frame)
            .setPositiveButton(R.string.action_ok) { _, _ -> onName(input.text.toString().trim()) }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    /** A plain list dialog; each entry runs its action when tapped. */
    private fun menu(title: CharSequence?, entries: List<Pair<CharSequence, () -> Unit>>) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(entries.map { it.first }.toTypedArray()) { _, i -> entries[i].second() }
            .show()
    }

    /** A single-choice dialog that closes as soon as something is picked. */
    private fun choice(titleRes: Int, labels: List<CharSequence>, checked: Int, onPick: (Int) -> Unit) =
        AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, i ->
                dialog.dismiss()
                onPick(i)
            }

    private fun showSortDialog() {
        val labels = SORT_LABELS.map { getString(it) }
        choice(R.string.action_sort, labels, prefs.sortBy.ordinal) { i ->
            prefs.sortBy = SortBy.entries[i]
            reload(0)
        }
            .setNeutralButton(R.string.sort_reverse) { _, _ ->
                prefs.sortReverse = !prefs.sortReverse
                reload(0)
            }
            .show()
    }

    private fun showMoreMenu() {
        val entries = mutableListOf<Pair<CharSequence, () -> Unit>>(
            getString(R.string.search_action) to { openScreen(SearchActivity::class.java, REQUEST_PICK) },
            getString(R.string.places_title) to { openScreen(PlacesActivity::class.java, REQUEST_PICK) },
            getString(R.string.action_new_folder) to { newFolder() },
            getString(R.string.action_select) to { enterSelection(null) },
        )
        if (roots.size > 1) entries += getString(R.string.action_storage) to { chooseStorage() }
        entries += getString(R.string.action_wifi_transfer) to { openScreen(TransferActivity::class.java, REQUEST_TRANSFER) }
        entries += getString(R.string.action_calibre_library) to { openScreen(CalibreLibraryActivity::class.java, REQUEST_TRANSFER) }
        entries += getString(R.string.action_calibre_device) to { openScreen(CalibreDeviceActivity::class.java, REQUEST_TRANSFER) }
        entries += getString(R.string.action_storage_usage) to { openScreen(StorageActivity::class.java, REQUEST_USAGE) }
        entries += getString(R.string.action_refresh_screen) to { Eink.fullRefresh(this) }
        entries += getString(R.string.action_settings) to { showSettings() }
        menu(null, entries)
    }

    /** Opens one of the side screens for the current folder ("dir" is the extra both of them read). */
    @Suppress("DEPRECATION") // the replacement lives in AndroidX, which this app does not use
    private fun openScreen(screen: Class<out Activity>, request: Int) =
        startActivityForResult(Intent(this, screen).putExtra(StorageActivity.EXTRA_DIR, currentDir.path), request)

    @Deprecated("Deprecated in the platform; see openScreen")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQUEST_TRANSFER -> reload() // files arrived over Wi-Fi
            REQUEST_PICK -> data?.getStringExtra(SearchActivity.RESULT_PATH)?.let { path ->
                // A folder is opened; a file is shown in its folder and then opened.
                val picked = File(path)
                val isDir = data.getBooleanExtra(SearchActivity.RESULT_IS_DIR, false)
                val dir = if (isDir) picked else picked.parentFile
                if (dir != null && rootOf(dir) != null) {
                    if (!isDir) reveal = picked
                    load(dir, 0)
                }
            }
            REQUEST_USAGE -> data?.getStringExtra(StorageActivity.RESULT_DIR)?.let { path ->
                val dir = File(path)
                if (rootOf(dir) != null) load(dir, 0)
            }
        }
    }

    private fun showSettings() {
        val language = prefs.language?.let { Locales.displayName(it) } ?: getString(R.string.language_system)
        val textSize = getString(TEXT_SIZE_LABELS[prefs.textSize.coerceIn(TEXT_SIZE_LABELS.indices)])
        menu(
            getString(R.string.action_settings), listOf(
                row(R.string.settings_language, language) to { chooseLanguage() },
                row(R.string.settings_show_hidden, onOff(prefs.showHidden)) to {
                    prefs.showHidden = !prefs.showHidden
                    reload()
                },
                row(R.string.settings_volume_keys, onOff(prefs.volumeKeysTurnPages)) to {
                    prefs.volumeKeysTurnPages = !prefs.volumeKeysTurnPages
                },
                row(R.string.settings_text_size, textSize) to { chooseTextSize() },
                row(R.string.settings_thumbnails, onOff(prefs.showThumbnails)) to {
                    prefs.showThumbnails = !prefs.showThumbnails
                    applyThumbnails()
                },
                row(R.string.settings_auto_refresh, refreshLabel(prefs.fullRefreshEvery)) to { chooseAutoRefresh() },
                row(R.string.settings_refresh_method, getString(refreshMethodLabel())) to { Eink.fullRefresh(this) },
                getString(R.string.settings_about) to { showAbout() },
            )
        )
    }

    /** Covers cost an extra screen refresh per page, so they are off unless the user asks. */
    private fun applyThumbnails() {
        list.thumbnails = if (prefs.showThumbnails) Thumbnails(this) else null
    }

    private fun row(labelRes: Int, value: String) = getString(R.string.setting_row, getString(labelRes), value)

    private fun onOff(on: Boolean) = getString(if (on) R.string.on else R.string.off)

    private fun refreshLabel(every: Int) =
        if (every > 0) getString(R.string.auto_refresh_every, every) else getString(R.string.auto_refresh_off)

    private fun refreshMethodLabel() = if (Eink.isOnyx) R.string.refresh_method_onyx else R.string.refresh_method_flash

    private fun chooseLanguage() {
        val tags = listOf<String?>(null) + Locales.SUPPORTED
        val labels = tags.map { tag -> tag?.let { Locales.displayName(it) } ?: getString(R.string.language_system) }
        choice(R.string.settings_language, labels, tags.indexOf(prefs.language)) { i ->
            if (tags[i] != prefs.language) {
                prefs.language = tags[i]
                recreate() // the new language is applied in attachBaseContext
            }
        }.show()
    }

    private fun chooseTextSize() {
        choice(R.string.settings_text_size, TEXT_SIZE_LABELS.map { getString(it) }, prefs.textSize) { i ->
            prefs.textSize = i
            list.textSizeLevel = i
        }.show()
    }

    private fun chooseAutoRefresh() {
        val labels = REFRESH_CHOICES.map { refreshLabel(it) }
        choice(R.string.settings_auto_refresh, labels, REFRESH_CHOICES.indexOf(prefs.fullRefreshEvery)) { i ->
            prefs.fullRefreshEvery = REFRESH_CHOICES[i]
            pageTurns = 0
        }.show()
    }

    @Suppress("DEPRECATION") // the flags overload only exists on Android 13+
    private fun showAbout() {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            packageManager.getPackageInfo(packageName, 0)
        }
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.about_text, info.versionName.orEmpty()))
            .setPositiveButton(R.string.action_ok, null)
            .show()
    }

    // ---- Small helpers ----

    /** Posts [block] to the main thread unless the activity is already gone. */
    private fun onMain(block: () -> Unit) {
        main.post { if (!isDestroyed) block() }
    }

    private fun quantity(pluralsRes: Int, n: Int) = resources.getQuantityString(pluralsRes, n, n)

    private fun toast(text: CharSequence) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val KEY_DIR = "current_dir"
        const val REQUEST_STORAGE = 1
        const val REQUEST_TRANSFER = 2
        const val REQUEST_USAGE = 3
        const val REQUEST_PICK = 4
        const val PROGRESS_MS = 500L
        const val APK_MIME = "application/vnd.android.package-archive"
        // Same order as SortBy.
        val SORT_LABELS =
            listOf(R.string.sort_by_name, R.string.sort_by_date, R.string.sort_by_size, R.string.sort_by_type)
        val TEXT_SIZE_LABELS = listOf(R.string.text_size_normal, R.string.text_size_large, R.string.text_size_xlarge)
        val REFRESH_CHOICES = listOf(0, 5, 10, 20)
    }
}
