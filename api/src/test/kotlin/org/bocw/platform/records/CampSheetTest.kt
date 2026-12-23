package org.bocw.platform.records

import java.io.File
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Reading, cleaning and joining, on made-up rows only (SampleSheet). */
class CampSheetTest {
    private val today = LocalDate.of(2026, 12, 23)
    private val sheet = CampSheet(today)

    @Test
    fun `dates are read as the office writes them, and a wrong one is dropped`() {
        fun date(raw: String, month: String? = null) = sheet.campDate(raw, month)?.toString()
        assertEquals("2025-07-21", date("21/07/2025"))
        assertEquals("2025-07-21", date("21-7-25"))
        assertEquals("2025-07-21", date("21st July 2025"))
        assertEquals("2025-07-25", date("25th & 26th July -2025"))
        assertEquals("2025-07-21", date("45859"))
        assertEquals("2025-08-05", date("08/05/2025", "August"), "day and month swapped, the month column says so")
        assertEquals("2025-05-08", date("08/05/2025", "May"))
        assertNull(date("21/07/2052"), "in the future")
        assertNull(date("31/02/2025"))
        assertNull(date("last week"))
    }

    @Test
    fun `card words with typing errors are understood, and a blank is never a no`() {
        assertEquals(CardStatus.APPROVED, CampSheet.status("Aproved"))
        assertEquals(CardStatus.APPROVED, CampSheet.status("YES"))
        assertEquals(CardStatus.NOT_APPROVED, CampSheet.status("Not Approved"))
        assertEquals(CardStatus.REJECTED, CampSheet.status("Rejcted"))
        assertEquals(CardStatus.WAITING, CampSheet.status("Pending at office"))
        assertNull(CampSheet.status("???"))
        assertEquals(CardReceived.YES, CampSheet.received("Recived by brother"))
        assertEquals(CardReceived.NO, CampSheet.received("Not received"))
        assertNull(CampSheet.received(null))
    }

    @Test
    fun `registration numbers are the same with or without leading zeros and lost slashes`() {
        assertEquals("ALOSMP/2025/01201", Registration.clean(" alosmp/2025//01201 "))
        assertEquals("ALOSMP/2025/01205", Registration.clean("ALOSMP2025/01205"))
        assertEquals(Registration.key("ALOSMP/2025/1204"), Registration.key("ALOSMP/2025/01204"))
        assertNull(Registration.key("RCP90011201"))
        assertEquals("1201", Registration.lastDigits("ALOSMP/2025/01201"))
    }

    @Test
    fun `people are joined only when the names agree`() {
        assertTrue(MergeRows.samePerson("ramesh kumar", "ramesh kumarr"))
        assertTrue(MergeRows.samePerson("k ramesh", "ramesh kumar"))
        assertFalse(MergeRows.samePerson("ramesh kumar", "suresh kumar reddy"))
        assertFalse(MergeRows.samePerson("sample venkatesh", "sample padmavathi"))
    }

    @Test
    fun `the sample workbook becomes ten people`() {
        val clean = sheet.clean(SampleSheet.tabs(today))
        assertEquals(mapOf("HYD" to 9, "RR" to 2), clean.tabs)
        val merged = MergeRows.merge(clean.rows)
        assertEquals(10, merged.workers.size)
        val lakshmi = merged.workers.single { it.refs.size == 2 }
        assertEquals(CardStatus.APPROVED, lakshmi.status); assertEquals(CardReceived.YES, lakshmi.received); assertEquals(2, lakshmi.camps.size)
        assertEquals("ALOSMP/2025/1204", lakshmi.registrationNo)
        assertEquals(3, merged.workers.count { it.phone == "+91" + SampleSheet.SHARED_PHONE })
        assertEquals(2, merged.workers.count { it.phone == null }, "none written down, and one that is no mobile")
        val clash = merged.workers.filter { "registration_clash" in it.checks }
        assertEquals(2, clash.size); assertTrue(clash.all { it.registrationNo == null })
        assertEquals(1, merged.clashes.size)
        assertEquals(listOf(Finding("HYD!8", "mobile.unusable")), clean.findings.filter { it.code == "mobile.unusable" })
        assertEquals(CardStatus.RENEWAL, merged.workers.single { it.renewal }.status)
        assertTrue(clean.findings.none { f -> f.ref.contains("Sample") || f.code.contains("6000") })
    }

    @Test
    fun `an xlsx file is read with its merged cells`() {
        val file = File.createTempFile("sample", ".xlsx")
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                fun part(name: String, xml: String) { zip.putNextEntry(ZipEntry(name)); zip.write(xml.toByteArray()); zip.closeEntry() }
                val ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
                val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                part("xl/workbook.xml", """<workbook xmlns="$ns" xmlns:r="$rel"><sheets><sheet name="HYD" sheetId="1" r:id="rId7"/></sheets></workbook>""")
                part("xl/_rels/workbook.xml.rels", """<Relationships><Relationship Id="rId7" Type="$rel/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
                part("xl/sharedStrings.xml", """<sst xmlns="$ns"><si><t>Sample</t></si><si><r><t>Two </t></r><r><t>parts</t></r></si></sst>""")
                part(
                    "xl/worksheets/sheet1.xml",
                    """<worksheet xmlns="$ns"><sheetData><row r="2"><c r="B2" t="s"><v>0</v></c><c r="C2"><v>6000009001</v></c></row>
                       <row r="3"><c r="C3" t="s"><v>1</v></c></row></sheetData><mergeCells><mergeCell ref="B2:B3"/></mergeCells></worksheet>""",
                )
            }
            val tab = Xlsx.read(file, setOf(1)).single()
            assertEquals("HYD", tab.name)
            assertEquals(mapOf(1 to "Sample", 2 to "6000009001"), tab.rows.single { it.number == 2 }.cells)
            assertEquals(mapOf(1 to "Sample", 2 to "Two parts"), tab.rows.single { it.number == 3 }.cells)
        } finally {
            file.delete()
        }
    }
}
