package com.dhiye.paperfiles.util

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import java.util.Locale

/**
 * In-app language choice that works on every Android version we support
 * (the system-level per-app language setting only exists on Android 13+).
 *
 * To add a language: add `res/values-<tag>/strings.xml`, then add the tag to
 * [SUPPORTED] and to `localeFilters` in app/build.gradle.kts.
 */
object Locales {

    val SUPPORTED = listOf("en", "bn")

    /** Name of a language written in that language, e.g. "বাংলা". */
    fun displayName(tag: String): String {
        val locale = Locale.forLanguageTag(tag)
        return locale.getDisplayName(locale).replaceFirstChar { it.titlecase(locale) }
    }

    fun wrap(base: Context): Context {
        val tag = Prefs(base).language
        val locale = if (tag == null) Resources.getSystem().configuration.locales[0]
        else Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        if (tag == null) return base
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }
}
