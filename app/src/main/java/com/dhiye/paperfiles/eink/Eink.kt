package com.dhiye.paperfiles.eink

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable

/**
 * E-ink specific screen handling.
 *
 * For now this only knows a vendor-neutral trick: painting the whole window black for a
 * moment and then repainting makes every pixel flip, which clears ghosting on any panel.
 * Vendor APIs (for example Onyx Boox update modes) can be added here behind the same call.
 */
object Eink {
    private const val FLASH_MS = 180L

    fun fullRefresh(activity: Activity) {
        val decor = activity.window.decorView
        decor.foreground = ColorDrawable(Color.BLACK)
        decor.postDelayed({ decor.foreground = null }, FLASH_MS)
    }
}
