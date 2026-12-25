package support.ankita.core.net

import android.content.Context
import android.os.Build
import support.ankita.api.BocwApi
import support.ankita.api.http.SessionExpiredException
import support.ankita.core.Settings
import support.ankita.core.store.SecureEtagCache
import support.ankita.core.store.SecureFiles
import support.ankita.core.store.SecureTokenStore

/**
 * Wiring for one app process: settings, encrypted files, the API client. Created once in Application.onCreate.
 * [onSessionExpired] is observed by the UI to go back to login.
 */
class CoreServices(context: Context, baseUrl: String, appName: String, versionName: String) {
    val app: Context = context.applicationContext
    val settings = Settings(app)
    val files = SecureFiles(app)
    val tokens = SecureTokenStore(files)
    val etags = SecureEtagCache(files)

    @Volatile var sessionExpiredListener: (() -> Unit)? = null

    val api = BocwApi(
        config = BocwApi.Config(baseUrl = baseUrl, userAgent = "$appName/$versionName (Android ${Build.VERSION.SDK_INT})"),
        tokens = tokens,
        etags = etags,
        language = { settings.language ?: "en" },
        onSessionExpired = { sessionExpiredListener?.invoke() },
    )

    /** Logout or "wrong person on this phone": drop tokens and caches. Work that was not sent yet stays, encrypted, and so does what [keep] names. */
    fun wipeLocalData(keep: Set<String> = emptySet()) {
        tokens.save(null)
        etags.clear()
        files.wipe(keep)
    }

    fun requireSignedIn() {
        if (!api.isSignedIn()) throw SessionExpiredException()
    }
}
