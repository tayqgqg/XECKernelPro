package me.weishu.kernelsu.ui.util

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** In-app language choice; works on Android 10, which has no per-app locale API. */
object AppLocale {
    private const val PREFS = "app_locale"
    private const val KEY = "tag"

    /** BCP 47 tag to display name. An empty tag follows the system. */
    val options = listOf(
        "" to "System / Sistem",
        "en" to "English",
        "id" to "Bahasa Indonesia",
        "ms" to "Bahasa Melayu",
        "es" to "Español",
        "pt-BR" to "Português (Brasil)",
        "ru" to "Русский",
        "vi" to "Tiếng Việt",
        "ja" to "日本語",
        "zh-CN" to "简体中文",
    )

    // Preferences are unreadable before first unlock: fall back to the system language.
    fun current(context: Context): String = runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "")
    }.getOrNull().orEmpty()

    fun save(context: Context, tag: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, tag).commit()
    }

    fun wrap(base: Context): Context {
        val tag = current(base)
        if (tag.isEmpty()) return base
        val locale = Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }
}
