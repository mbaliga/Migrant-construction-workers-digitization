package support.ankita.core.ui

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** Applies the in-app language pick (en/te/hi) to an Activity: call from attachBaseContext, then recreate() on change. */
object LocaleWrap {
    fun wrap(base: Context, lang: String?): Context {
        if (lang == null) return base
        val locale = Locale.forLanguageTag(lang)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }
}
