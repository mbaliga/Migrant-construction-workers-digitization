package support.ankita.core.crash

import android.content.Context
import java.io.File

/**
 * Crash handler stub (until the shared :crash-recovery module is adopted). Records only the exception class names and
 * stack frames, never messages (they can contain personal values), in app-private storage; nothing is uploaded and no
 * analytics SDK is used. The app may offer to share the last report with the NGO by email later.
 */
object CrashHandler {
    private const val FILE = "last-crash.txt"

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { File(app.noBackupFilesDir, FILE).writeText(describe(error)) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun lastReport(context: Context): String? = File(context.noBackupFilesDir, FILE).takeIf { it.exists() }?.readText()

    fun clear(context: Context) {
        File(context.noBackupFilesDir, FILE).delete()
    }

    internal fun describe(error: Throwable): String = buildString {
        var e: Throwable? = error
        var depth = 0
        while (e != null && depth < 5) {
            append(if (depth == 0) "" else "caused by: ").append(e.javaClass.name).append('\n')
            e.stackTrace.take(30).forEach { append("  at ").append(it.toString()).append('\n') }
            e = e.cause
            depth++
        }
    }
}
