package com.dhiye.paperfiles.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import com.dhiye.paperfiles.R
import com.dhiye.paperfiles.net.CalibreDevice
import com.dhiye.paperfiles.net.CalibreDevice.State
import com.dhiye.paperfiles.util.Locales
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Makes the reader show up in calibre on a computer as a wireless device, so "Send to device" puts
 * books into [EXTRA_DIR]. The connection lives only while this screen is visible.
 */
class CalibreDeviceActivity : Activity() {

    companion object {
        /** Absolute path of the folder books are saved under. */
        const val EXTRA_DIR = "dir"
        /** Each change is a slow e-ink refresh, so redraw at most this often. */
        private const val STATUS_INTERVAL_MS = 1000L
        private const val PREFS = "calibre_device"
        private const val KEY_ADDRESS = "address"
        private const val KEY_PASSWORD = "password"
    }

    private lateinit var dir: File
    private lateinit var stateView: TextView
    private lateinit var detailView: TextView
    private lateinit var countsView: TextView
    private lateinit var noteView: TextView

    private val main = Handler(Looper.getMainLooper())
    private var device: CalibreDevice? = null // main thread only
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Written by the engine's thread, read when the status is redrawn.
    @Volatile private var status = CalibreDevice.Status(State.SEARCHING)
    @Volatile private var lastTitle = ""
    @Volatile private var note: String? = null
    private val received = AtomicInteger()
    private val deleted = AtomicInteger()

    private var statusPending = false
    private var lastStatusAt = 0L

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Locales.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_DIR)
        if (path == null) {
            finish()
            return
        }
        dir = File(path)
        setContentView(R.layout.activity_calibre_device)
        // Some readers turn Wi-Fi off when the screen sleeps, which would cut a transfer short.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        stateView = findViewById(R.id.calibre_dev_state)
        detailView = findViewById(R.id.calibre_dev_detail)
        countsView = findViewById(R.id.calibre_dev_counts)
        noteView = findViewById(R.id.calibre_dev_note)
        findViewById<TextView>(R.id.calibre_dev_folder).text = getString(R.string.calibre_dev_folder, dir.path)
        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.calibre_dev_btn_connect).setOnClickListener { device?.retry() }
        findViewById<View>(R.id.calibre_dev_btn_address).setOnClickListener { askAddress() }
        findViewById<View>(R.id.calibre_dev_btn_password).setOnClickListener { askPassword() }
        redraw()
    }

    override fun onStart() {
        super.onStart()
        if (!::dir.isInitialized) return
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val name = getString(R.string.app_name) + " (" + Build.MODEL + ")"
        device = CalibreDevice(dir, filesDir, name, Build.MODEL, listener).apply {
            manualAddress = prefs.getString(KEY_ADDRESS, null)
            password = prefs.getString(KEY_PASSWORD, null)
            start()
        }
        registerNetworkCallback()
    }

    override fun onStop() {
        super.onStop()
        networkCallback?.let { cb ->
            try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        networkCallback = null
        val d = device ?: return
        device = null
        // stop() only closes sockets, but keep even that off the main thread (StrictMode counts it as network).
        Thread { d.stop() }.start()
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
    }

    // ---- Engine ------------------------------------------------------------------------------

    private val listener = object : CalibreDevice.Listener {
        override fun onStatus(status: CalibreDevice.Status) {
            this@CalibreDeviceActivity.status = status
            post()
        }

        override fun onBookReceived(file: File, title: String) {
            lastTitle = title
            received.incrementAndGet()
            post()
        }

        override fun onBookDeleted(file: File) {
            deleted.incrementAndGet()
            post()
        }

        override fun onProblem(problem: CalibreDevice.Problem, title: String) {
            val res = when (problem) {
                CalibreDevice.Problem.NO_SPACE -> R.string.calibre_dev_no_space
                CalibreDevice.Problem.WRITE_FAILED -> R.string.calibre_dev_write_failed
                CalibreDevice.Problem.BAD_NAME -> R.string.calibre_dev_bad_name
            }
            note = getString(res, title)
            post()
        }

        override fun onCalibreMessage(text: String) {
            note = getString(R.string.calibre_dev_message, text)
            post()
        }
    }

    private fun registerNetworkCallback() {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                device?.networkChanged(true)
            }

            override fun onLost(network: Network) {
                device?.networkChanged(false)
            }
        }
        try {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
            // Without callbacks the engine still notices a dead connection by its read timeout.
        }
    }

    // ---- Status ------------------------------------------------------------------------------

    private fun post() = main.post { scheduleStatus() }

    private val statusRunnable = Runnable {
        statusPending = false
        lastStatusAt = SystemClock.uptimeMillis()
        redraw()
    }

    /** Coalesces a burst of changes into one redraw per [STATUS_INTERVAL_MS]. */
    private fun scheduleStatus() {
        if (statusPending) return
        statusPending = true
        val wait = (lastStatusAt + STATUS_INTERVAL_MS - SystemClock.uptimeMillis()).coerceAtLeast(0)
        main.postDelayed(statusRunnable, wait)
    }

    private fun redraw() {
        val s = status
        val host = s.host
        val state = when (s.state) {
            State.SEARCHING -> if (host.isEmpty()) getString(R.string.calibre_dev_searching)
            else getString(R.string.calibre_dev_searching_at, host)
            State.NO_NETWORK -> getString(R.string.calibre_dev_no_wifi)
            State.CONNECTING -> getString(R.string.calibre_dev_connecting, host)
            State.CONNECTED -> getString(R.string.calibre_dev_connected, host)
            State.RECEIVING -> getString(R.string.calibre_dev_receiving, s.title, s.book, s.books)
            State.PASSWORD_NEEDED -> getString(R.string.calibre_dev_password_needed)
            State.PASSWORD_WRONG -> getString(R.string.calibre_dev_password_wrong)
            State.BUSY -> getString(R.string.calibre_dev_busy)
            State.EJECTED -> getString(R.string.calibre_dev_ejected)
            State.FAILED -> getString(R.string.calibre_dev_failed)
        }
        val detail = when (s.state) {
            State.SEARCHING, State.NO_NETWORK -> getString(R.string.calibre_dev_hint)
            State.CONNECTED -> if (s.library.isEmpty()) getString(R.string.calibre_dev_ready)
            else getString(R.string.calibre_dev_library, s.library) + "\n" + getString(R.string.calibre_dev_ready)
            State.CONNECTING, State.RECEIVING -> if (s.library.isEmpty()) "" else getString(R.string.calibre_dev_library, s.library)
            else -> ""
        }
        val r = received.get()
        val d = deleted.get()
        if (r > 0 || d > 0) setResult(RESULT_OK)
        val counts = listOfNotNull(
            if (r > 0) resources.getQuantityString(R.plurals.calibre_dev_received, r, r, lastTitle) else null,
            if (d > 0) resources.getQuantityString(R.plurals.calibre_dev_deleted, d, d) else null,
        ).joinToString("\n")
        setText(stateView, state)
        setText(detailView, detail)
        setText(countsView, counts)
        setText(noteView, note.orEmpty())
    }

    /** Skips identical text (each change is an e-ink refresh) and hides empty lines. */
    private fun setText(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
        val visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (view.visibility != visibility) view.visibility = visibility
    }

    // ---- Dialogs -----------------------------------------------------------------------------

    private fun askAddress() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        prompt(R.string.calibre_dev_address_message, R.string.calibre_dev_address_hint, prefs.getString(KEY_ADDRESS, "").orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI) { raw ->
            val text = raw.trim()
            if (text.isNotEmpty() && CalibreDevice.parseAddress(text) == null) {
                AlertDialog.Builder(this)
                    .setMessage(R.string.calibre_dev_address_invalid)
                    .setPositiveButton(R.string.action_ok, null)
                    .show()
                return@prompt
            }
            val value = text.ifEmpty { null }
            prefs.edit().apply { if (value == null) remove(KEY_ADDRESS) else putString(KEY_ADDRESS, value) }.apply()
            device?.manualAddress = value
            device?.retry()
        }
    }

    private fun askPassword() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        prompt(R.string.calibre_dev_password_message, 0, prefs.getString(KEY_PASSWORD, "").orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD) { text ->
            // Not trimmed: a space can be part of a password.
            val value = text.ifEmpty { null }
            prefs.edit().apply { if (value == null) remove(KEY_PASSWORD) else putString(KEY_PASSWORD, value) }.apply()
            device?.password = value
            device?.retry()
        }
    }

    private fun prompt(messageRes: Int, hintRes: Int, initial: String, inputType: Int, onText: (String) -> Unit) {
        val input = EditText(this).apply {
            setSingleLine(true)
            this.inputType = inputType
            textSize = 18f
            if (hintRes != 0) setHint(hintRes)
            setText(initial)
            setSelection(initial.length)
        }
        val frame = FrameLayout(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPaddingRelative(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setMessage(messageRes)
            .setView(frame)
            .setPositiveButton(R.string.action_ok) { _, _ -> onText(input.text.toString()) }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
    }
}
