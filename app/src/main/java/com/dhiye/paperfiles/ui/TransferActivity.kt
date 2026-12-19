package com.dhiye.paperfiles.ui

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.dhiye.paperfiles.R
import com.dhiye.paperfiles.net.TransferServer
import com.dhiye.paperfiles.util.Locales
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shows the address and PIN of a small web server that lets a browser on the same Wi-Fi upload
 * books into [EXTRA_DIR] (and download what is there). The server runs only while this screen is
 * visible.
 */
class TransferActivity : Activity() {

    companion object {
        /** Absolute path of the folder to serve. */
        const val EXTRA_DIR = "dir"
        private const val FIRST_PORT = 8080
        private const val LAST_PORT = 8090
        /** Each status change is a slow e-ink refresh, so redraw it at most this often. */
        private const val STATUS_INTERVAL_MS = 1000L
    }

    private lateinit var dir: File
    private lateinit var pin: String
    private lateinit var addressView: TextView
    private lateinit var messageView: TextView
    private lateinit var hintView: View
    private lateinit var pinRow: View
    private lateinit var statusView: TextView

    /** Server start/stop and interface lookups run here, in order; results come back through [main]. */
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var server: TransferServer? = null // only touched on [io]
    @Volatile private var port = -1

    private val received = AtomicInteger()
    @Volatile private var lastReceived = ""
    private var statusPending = false
    private var lastStatusAt = 0L
    private var shown: String? = null // what the address area shows now, to skip identical redraws
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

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
        pin = TransferServer.newPin()
        setContentView(R.layout.activity_transfer)
        // Some readers turn Wi-Fi off when the screen sleeps, which would cut an upload short.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        addressView = findViewById(R.id.transfer_address)
        messageView = findViewById(R.id.transfer_message)
        hintView = findViewById(R.id.transfer_hint)
        pinRow = findViewById(R.id.transfer_pin_row)
        statusView = findViewById(R.id.transfer_status)
        findViewById<TextView>(R.id.transfer_pin).text = pin
        findViewById<TextView>(R.id.transfer_folder).text = getString(R.string.transfer_folder, dir.path)
        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
    }

    override fun onStart() {
        super.onStart()
        if (!::dir.isInitialized) return
        io.execute { startServer() }
        registerNetworkCallback()
    }

    override fun onResume() {
        super.onResume()
        if (::dir.isInitialized) refreshAddress()
    }

    override fun onStop() {
        super.onStop()
        if (!::dir.isInitialized) return
        networkCallback?.let { cb ->
            try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        networkCallback = null
        io.execute {
            server?.stop()
            server = null
            port = -1
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        io.execute { server?.stop(); server = null } // in case onStop never ran
        io.shutdown()
    }

    // ---- Server ------------------------------------------------------------------------------

    private val listener = object : TransferServer.Listener {
        override fun onFileReceived(name: String) {
            lastReceived = name
            received.incrementAndGet()
            main.post { scheduleStatus() }
        }
    }

    private fun startServer() {
        if (server != null) return
        // 8080 is the usual choice; another app (or a server not yet torn down) may hold it.
        for (p in FIRST_PORT..LAST_PORT) {
            val s = TransferServer(dir, pin, listener)
            try {
                s.start(p)
                server = s
                port = p
                break
            } catch (_: IOException) {
                s.stop()
            }
        }
        val ip = findIpv4()
        main.post { showAddress(ip) }
    }

    private fun refreshAddress() {
        try {
            io.execute {
                val ip = findIpv4()
                main.post { showAddress(ip) }
            }
        } catch (_: RejectedExecutionException) {
            // A late network callback after onDestroy: nothing left to update.
        }
    }

    private fun showAddress(ip: String?) {
        val p = port
        val text = when {
            p < 0 -> getString(R.string.transfer_failed)
            ip == null -> getString(R.string.transfer_no_wifi)
            else -> "http://$ip:$p"
        }
        if (text == shown) return
        shown = text
        val ok = p >= 0 && ip != null
        addressView.text = if (ok) text else ""
        messageView.text = if (ok) "" else text
        addressView.visibility = if (ok) View.VISIBLE else View.GONE
        hintView.visibility = addressView.visibility
        pinRow.visibility = addressView.visibility
        messageView.visibility = if (ok) View.GONE else View.VISIBLE
    }

    /** Wi-Fi coming and going (or a new DHCP address) changes what we must show. */
    private fun registerNetworkCallback() {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refreshAddress()
            override fun onLost(network: Network) = refreshAddress()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = refreshAddress()
        }
        try {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
            // Without callbacks we still re-check on every resume.
        }
    }

    /** The device's LAN IPv4 address, preferring Wi-Fi (wlan*) over other interfaces such as a hotspot. */
    private fun findIpv4(): String? {
        var fallback: String? = null
        try {
            for (ni in NetworkInterface.getNetworkInterfaces() ?: return null) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress || !addr.isSiteLocalAddress) continue
                    val host = addr.hostAddress ?: continue
                    if (ni.name.startsWith("wlan")) return host
                    if (fallback == null) fallback = host
                }
            }
        } catch (_: Exception) {
            // SocketException while interfaces change: treat as "no address" until the next callback.
        }
        return fallback
    }

    // ---- Status line -------------------------------------------------------------------------

    private val statusRunnable = Runnable {
        statusPending = false
        lastStatusAt = SystemClock.uptimeMillis()
        val n = received.get()
        if (n > 0) {
            setResult(RESULT_OK)
            statusView.text = resources.getQuantityString(R.plurals.transfer_received, n, n, lastReceived)
        }
    }

    /** Coalesces a burst of received files into one redraw per [STATUS_INTERVAL_MS]. */
    private fun scheduleStatus() {
        if (statusPending) return
        statusPending = true
        val wait = (lastStatusAt + STATUS_INTERVAL_MS - SystemClock.uptimeMillis()).coerceAtLeast(0)
        main.postDelayed(statusRunnable, wait)
    }
}
