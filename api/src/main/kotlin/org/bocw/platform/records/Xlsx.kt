package org.bocw.platform.records

import java.io.InputStream
import java.math.BigDecimal
import java.util.zip.ZipFile
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants.CHARACTERS
import javax.xml.stream.XMLStreamConstants.CDATA
import javax.xml.stream.XMLStreamConstants.END_ELEMENT
import javax.xml.stream.XMLStreamConstants.START_ELEMENT
import javax.xml.stream.XMLStreamReader

/** One row of a tab: its number in the sheet (1-based, what the office sees) and the written cells by column (0 = A). */
class SheetRow(val number: Int, val cells: Map<Int, String>)

class SheetTab(val name: String, val rows: List<SheetRow>)

/**
 * Reads the cell values of an .xlsx file: text, numbers (written out in full, never 9.8E9) and TRUE/FALSE. Dates stay the serial number
 * Excel stores. A merged block has its value in the top left cell only, as in the file; [fillMerged] copies it to the whole block.
 */
object Xlsx {
    /** Far above any office workbook; stops a crafted file from filling the server's memory. */
    private const val MAX_PART_BYTES = 512L * 1024 * 1024

    private val xml: XMLInputFactory = XMLInputFactory.newInstance().apply {
        setProperty(XMLInputFactory.SUPPORT_DTD, false)
        setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        setProperty(XMLInputFactory.IS_COALESCING, true)
    }

    fun read(file: java.io.File, fillMerged: Set<Int> = emptySet()): List<SheetTab> = ZipFile(file).use { zip ->
        val strings = zip.part("xl/sharedStrings.xml")?.use(::sharedStrings).orEmpty()
        val targets = HashMap<String, String>()
        zip.part("xl/_rels/workbook.xml.rels")!!.use { s -> s.elements("Relationship") { r -> targets[r.attr("Id")!!] = r.attr("Target")!! } }
        val tabs = ArrayList<Pair<String, String>>()
        (zip.part("xl/workbook.xml") ?: error("not an Excel workbook")).use { s ->
            s.elements("sheet") { r ->
                val rel = (0 until r.attributeCount).first { r.getAttributeLocalName(it) == "id" }
                tabs += r.attr("name")!! to targets.getValue(r.getAttributeValue(rel))
            }
        }
        tabs.map { (name, target) ->
            val path = if (target.startsWith("/")) target.drop(1) else "xl/$target"
            SheetTab(name.trim(), zip.part(path)!!.use { rows(it, strings, fillMerged) })
        }
    }

    private fun ZipFile.part(name: String): InputStream? = getEntry(name)?.let { e ->
        require(e.size in 0..MAX_PART_BYTES) { "the workbook is too large" }
        getInputStream(e).buffered()
    }

    private fun XMLStreamReader.attr(name: String): String? = getAttributeValue(null, name)

    private fun InputStream.elements(name: String, on: (XMLStreamReader) -> Unit) {
        val r = xml.createXMLStreamReader(this)
        while (r.hasNext()) if (r.next() == START_ELEMENT && r.localName == name) on(r)
    }

    /** `si` entries, each the text of its `t` parts (a rich text cell has several); phonetic hints (`rPh`) are not part of the text. */
    private fun sharedStrings(s: InputStream): List<String> {
        val out = ArrayList<String>()
        val r = xml.createXMLStreamReader(s)
        val sb = StringBuilder()
        var inText = false
        var phonetic = false
        while (r.hasNext()) when (r.next()) {
            START_ELEMENT -> when (r.localName) { "si" -> sb.setLength(0); "rPh" -> phonetic = true; "t" -> inText = !phonetic }
            CHARACTERS, CDATA -> if (inText) sb.append(r.text)
            END_ELEMENT -> when (r.localName) { "t" -> inText = false; "rPh" -> phonetic = false; "si" -> out += sb.toString() }
        }
        return out
    }

    private fun rows(s: InputStream, strings: List<String>, fillMerged: Set<Int>): List<SheetRow> {
        val out = ArrayList<SheetRow>()
        val merged = ArrayList<IntArray>()
        val r = xml.createXMLStreamReader(s)
        var number = 0
        var cells = HashMap<Int, String>()
        var column = -1
        var type = ""
        var text: StringBuilder? = null
        while (r.hasNext()) when (r.next()) {
            START_ELEMENT -> when (r.localName) {
                "row" -> { number = r.attr("r")?.toInt() ?: (number + 1); cells = HashMap(); column = -1 }
                "c" -> { column = r.attr("r")?.let { cell(it)[0] } ?: (column + 1); type = r.attr("t").orEmpty() }
                "v", "t" -> text = StringBuilder()
                "mergeCell" -> r.attr("ref")!!.split(':').takeIf { it.size == 2 }?.let { (a, b) -> merged += cell(a) + cell(b) }
            }
            CHARACTERS, CDATA -> text?.append(r.text)
            END_ELEMENT -> when (r.localName) {
                "v", "t" -> {
                    val raw = text?.toString().orEmpty()
                    text = null
                    val value = when (type) {
                        "s" -> strings.getOrNull(raw.trim().toIntOrNull() ?: -1).orEmpty()
                        "str", "inlineStr", "d" -> raw
                        "b" -> if (raw.trim() == "1") "TRUE" else "FALSE"
                        "e" -> ""                                   // #N/A and friends
                        else -> number(raw)
                    }.trim()
                    if (value.isNotEmpty()) cells[column] = value
                }
                "row" -> if (cells.isNotEmpty()) out += SheetRow(number, cells)
            }
        }
        if (merged.isEmpty() || fillMerged.isEmpty()) return out
        val byNumber = out.associateBy { it.number }
        for ((c1, r1, c2, r2) in merged) for (c in c1..c2) {
            if (c !in fillMerged) continue
            val value = byNumber[r1]?.cells?.get(c1) ?: continue
            for (n in r1..r2) byNumber[n]?.let { row -> (row.cells as HashMap).putIfAbsent(c, value) }
        }
        return out
    }

    private fun number(raw: String): String = raw.trim().toBigDecimalOrNull()?.let { plain(it) } ?: raw

    private fun plain(d: BigDecimal): String = d.stripTrailingZeros().toPlainString()

    /** "AB12" -> [27, 12] (column from 0, row from 1). */
    private fun cell(ref: String): IntArray {
        var c = 0
        var i = 0
        while (i < ref.length && ref[i].isLetter()) c = c * 26 + (ref[i++].uppercaseChar() - 'A' + 1)
        return intArrayOf(c - 1, ref.substring(i).toIntOrNull() ?: 0)
    }
}
