package com.dhiye.paperfiles.eink

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import java.lang.reflect.Method

/**
 * E-ink specific screen handling.
 *
 * On Onyx Boox the firmware adds public methods to `android.view.View`. `View.refreshScreen(int mode)`
 * asks SurfaceFlinger to redraw the view's area on the panel with a given waveform; with
 * [ONYX_GC_MODE] that is a real full (GC16) refresh, the same one the Boox "refresh" button does.
 * Onyx exempts these methods from Android's hidden-API checks, so plain reflection reaches them.
 * (Their other helpers, such as `View.invalidate(int)` and `android.onyx.ViewUpdateHelper`, are
 * blocked for apps and are not used.)
 *
 * Everywhere else, and if the call ever fails, we fall back to a vendor-neutral trick: painting the
 * window black for a moment and then repainting makes every pixel flip, which clears ghosting on
 * any panel.
 */
object Eink {
    private const val FLASH_MS = 180L

    /** `ViewUpdateHelper.UI_GC_MODE` in the Onyx firmware: GC16 waveform | full update | wait. */
    private const val ONYX_GC_MODE = 98

    /**
     * Callers often ask for a refresh just before the screen changes (a page turn, a menu closing).
     * The Onyx call refreshes what is on the panel *now*, so wait for the new frame first.
     */
    private const val SETTLE_MS = 300L

    private val onyxRefresh: Method? by lazy {
        if (!Build.MANUFACTURER.equals("ONYX", ignoreCase = true)) return@lazy null
        try {
            View::class.java.getMethod("refreshScreen", Int::class.javaPrimitiveType)
        } catch (_: Throwable) {
            null
        }
    }

    /** True on an Onyx Boox whose firmware lets us ask for a real full refresh. */
    val isOnyx: Boolean get() = onyxRefresh != null

    /** Clears ghosting: a native full refresh on Onyx, a short black flash elsewhere. */
    fun fullRefresh(activity: Activity) {
        val decor = activity.window.decorView
        val method = onyxRefresh
        if (method == null) {
            flash(decor)
            return
        }
        decor.postDelayed({
            if (decor.isAttachedToWindow && !callOnyx(method, decor)) flash(decor)
        }, SETTLE_MS)
    }

    private fun callOnyx(method: Method, view: View): Boolean = try {
        method.invoke(view, ONYX_GC_MODE)
        true
    } catch (_: Throwable) {
        false
    }

    private fun flash(decor: View) {
        decor.foreground = ColorDrawable(Color.BLACK)
        decor.postDelayed({ decor.foreground = null }, FLASH_MS)
    }
}
