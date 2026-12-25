package support.ankita.api.validation

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** A day as people write it from the card: 25-12-2026, 25/12/2026, 5.1.2026. */
object BoardDate {
    private val WRITTEN = DateTimeFormatter.ofPattern("d-M-uuuu").withResolverStyle(ResolverStyle.STRICT)

    /** For the server (2026-12-25), or null when it is no day, a day to come, or longer ago than any card. */
    fun parse(typed: String, today: LocalDate = LocalDate.now()): String? =
        runCatching { LocalDate.parse(typed.trim().replace('/', '-').replace('.', '-'), WRITTEN) }.getOrNull()?.takeIf { it <= today && it.year >= 1996 }?.toString()
}
