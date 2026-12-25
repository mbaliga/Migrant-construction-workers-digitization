package support.ankita.core.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Dates as the worker reads them ("14 Mar 2027"), in the app language. */
object Dates {
    /** Phones know no Bhojpuri dates; Hindi ones read the same. */
    private fun appLocale(): Locale = Locale.getDefault().let { if (it.language == "bho") Locale.forLanguageTag("hi-IN") else it }

    fun day(iso: String?, locale: Locale = appLocale()): String {
        if (iso.isNullOrBlank()) return ""
        val d = runCatching { LocalDate.parse(iso.take(10)) }.getOrNull() ?: return iso
        return d.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
    }

    fun day(date: LocalDate?, locale: Locale = appLocale()): String =
        date?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)) ?: ""

    fun dateTime(iso: String?, locale: Locale = appLocale()): String {
        if (iso.isNullOrBlank()) return ""
        val i = runCatching { Instant.parse(iso) }.getOrNull() ?: return iso
        return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale)
            .format(i.atZone(ZoneId.systemDefault()))
    }
}
