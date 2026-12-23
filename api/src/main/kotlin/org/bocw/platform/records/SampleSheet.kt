package org.bocw.platform.records

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * A made-up workbook in the NGO's layout, typing errors included, for the test server and the tests. Nobody in it exists: the names are
 * "Sample ...", the mobiles start with 6000 009, the office code ALOSMP is no labour office.
 */
object SampleSheet {
    const val SHARED_PHONE = "6000009001"
    private val HEAD = listOf(
        "S.No", "Date of the Camp", "Month", "", "", "Community/Site", "Mandal", "Filed Worker Name", "Name of the Worker", "Mobile No", "Village", "Receipt No",
        "Labour Card Approved", "Registration No", "Labour card Delivered", "E-shram", "PMSBY", "Health Screening",
    )

    private class Line(
        val name: String, val phone: String?, val receipt: String?, val approved: String?, val registration: String?, val delivered: String?,
        val site: String = "Sample Site One", val day: Long = 30, val village: String = "Sample Village", val eshram: String = "Yes",
    )

    fun tabs(today: LocalDate): List<SheetTab> = listOf(
        SheetTab("INDEX", listOf(SheetRow(1, mapOf(0 to "Sample workbook, nobody in it is real")))),
        tab("HYD", today, listOf(
            // one mobile for three people: the code alone does not say who is signing in
            Line("Sample Yadamma", SHARED_PHONE, "RCP90011201", "Yes", "ALOSMP/2025/01201", "Yes"),
            Line("Sample Mallesh", SHARED_PHONE, "RCP90011202", "Aproved", "ALOSMP/2025/01202", "No"),
            Line("Sample Srinu", SHARED_PHONE, "RCP90011203", "Pending", null, null),
            // the same person at two camps, the second time with the card
            Line("Sample Lakshmi", "6000009004", "RCP90011204", "Pending", null, null, day = 90),
            Line("SAMPLE LAKSHMI", "60000 09004", "RCP90011204", "Yes", "ALOSMP/2025/1204", "Recived", site = "Sample Site Two", day = 20),
            // no mobile at all: staff give a one-time code
            Line("Sample Balaiah", null, null, "Yes", "ALOSMP2025/01205", "Yes"),
            Line("Sample Narsamma", "12345", "RCP90011206", "Not Approved", null, "No"),
            // one number on two different people
            Line("Sample Venkatesh", "6000009007", null, "Yes", "ALOSMP/2025/01207", "Yes"),
            Line("Sample Padmavathi", "6000009008", null, "Yes", "ALOSMP/2025/01207", null),
        )),
        tab("RR", today, listOf(
            Line("Sample Anjaiah", "6000009009", "Renewal", "Renewal", "ALOSMP/2023/01209", null, eshram = "No"),
            Line("Sample Kavitha", "6000009010", "RCP90011210", "Rejected", null, "No"),
        )),
    )

    private fun tab(name: String, today: LocalDate, lines: List<Line>): SheetTab {
        val head = SheetRow(1, HEAD.withIndex().filter { it.value.isNotEmpty() }.associate { it.index to it.value })
        return SheetTab(name, listOf(head) + lines.mapIndexed { i, l ->
            val date = today.minusDays(l.day)
            val cells = listOf(
                "${i + 1}", ChronoUnit.DAYS.between(LocalDate.of(1899, 12, 30), date).toString(), null, null, null, l.site, "Sample Mandal", "Sample Staff", l.name, l.phone, l.village,
                l.receipt, l.approved, l.registration, l.delivered, l.eshram, "No", "Yes",
            )
            SheetRow(i + 2, cells.withIndex().filter { it.value != null }.associate { it.index to it.value!! })
        })
    }
}
