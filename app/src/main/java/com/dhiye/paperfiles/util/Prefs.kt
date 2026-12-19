package com.dhiye.paperfiles.util

import android.content.Context
import com.dhiye.paperfiles.fs.SortBy

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var sortBy: SortBy
        get() = SortBy.entries.getOrElse(sp.getInt("sort_by", 0)) { SortBy.NAME }
        set(v) = sp.edit().putInt("sort_by", v.ordinal).apply()

    var sortReverse: Boolean
        get() = sp.getBoolean("sort_reverse", false)
        set(v) = sp.edit().putBoolean("sort_reverse", v).apply()

    var showHidden: Boolean
        get() = sp.getBoolean("show_hidden", false)
        set(v) = sp.edit().putBoolean("show_hidden", v).apply()

    var volumeKeysTurnPages: Boolean
        get() = sp.getBoolean("volume_keys", true)
        set(v) = sp.edit().putBoolean("volume_keys", v).apply()

    /** BCP 47 tag such as "bn", or null to follow the system. */
    var language: String?
        get() = sp.getString("language", null)
        set(v) = sp.edit().putString("language", v).apply()

    /** 0 = normal, 1 = large, 2 = extra large. */
    var textSize: Int
        get() = sp.getInt("text_size", 0)
        set(v) = sp.edit().putInt("text_size", v).apply()

    /** Flash the whole screen after this many page turns to clear ghosting; 0 = never. */
    var fullRefreshEvery: Int
        get() = sp.getInt("full_refresh_every", 0)
        set(v) = sp.edit().putInt("full_refresh_every", v).apply()

    /** Cover thumbnails for books and pictures in the list; off by default (costs battery and a redraw). */
    var showThumbnails: Boolean
        get() = sp.getBoolean("thumbnails", false)
        set(v) = sp.edit().putBoolean("thumbnails", v).apply()
}
