package support.ankita.core

import android.content.Context
import androidx.core.content.edit

/**
 * Non-secret preferences (language, interaction mode, data saver). The only file included in Android backup
 * (see res/xml backup rules); tokens, keys and cached personal data are never in it.
 */
class Settings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** en, te or hi; null until the first-run language pick. */
    var language: String?
        get() = prefs.getString("language", null)
        set(value) = prefs.edit { putString("language", value) }

    /** Regular (bottom tabs, default) or asoc (rooms; arrives with the shared :interaction-mode module). */
    var interactionMode: String
        get() = prefs.getString("interaction_mode", "regular") ?: "regular"
        set(value) = prefs.edit { putString("interaction_mode", value) }

    var dataSaver: Boolean
        get() = prefs.getBoolean("data_saver", false)
        set(value) = prefs.edit { putBoolean("data_saver", value) }

    companion object {
        const val FILE = "settings"
        val LANGUAGES = listOf("en", "te", "hi")
    }
}
