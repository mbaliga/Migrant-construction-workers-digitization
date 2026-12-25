package support.ankita.api

import support.ankita.api.consent.ConsentNotice
import support.ankita.api.consent.WorkerForm
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The notice both apps show and play (apps/tools/consent_notice.py) and the fields that carry the answer to the server. */
class ConsentNoticeTest {
    private val notice = ConsentNotice.parse(listOf("../core-android", "apps/core-android", "core-android").map { File(it, "src/main/res/raw/consent_notice.json") }.first { it.isFile }.readText())

    @Test
    fun `every language says the same things, in its own script`() {
        assertEquals(setOf("en", "te", "hi", "ur", "or", "bho", "kn", "ta"), notice.languages.map { it.code }.toSet())
        val en = notice.languages.first { it.code == "en" }
        for (l in notice.languages) {
            assertEquals(en.parts.map { it.lines.size }, l.parts.map { it.lines.size }, l.code)
            assertTrue(l.spoken.all { it.isNotBlank() } && l.yes.isNotBlank() && l.no.isNotBlank() && l.voices.isNotEmpty(), l.code)
            if (l.code != "en") assertTrue(l.spoken.zip(en.spoken).none { (a, b) -> a == b }, "${l.code} is not translated")
        }
        // somebody who has a record already is not told that a no means that nothing is written down
        val again = en.rowsFor("Remind me")
        assertEquals("Remind me" to true, again.first())
        assertTrue(again.none { "You can say no" in it.first } && again.any { "My permissions" in it.first } && again.any { "Aadhaar" in it.first })
        for (l in notice.languages) assertEquals(again.size, l.rowsFor("x").size, l.code)
        // what an informed yes needs to have heard: identity papers, bank account, who sees it, and that no is an answer
        val all = en.spoken.joinToString(" ")
        for (word in listOf("Aadhaar", "bank account", "welfare board", "You can say no", "complaint")) assertTrue(word in all, word)
    }

    @Test
    fun `nothing is marked as checked before a native speaker has checked it, and the version says draft until then`() {
        if (notice.languages.any { !it.reviewed }) assertTrue("draft" in notice.version)
        assertTrue(notice.version.length <= 40)
    }

    @Test
    fun `the yes goes to the server with the notice, the language and how it was heard`() {
        val f = WorkerForm.consent(notice, "ur", played = false).toMap()
        assertEquals(mapOf("consent.enrollment" to "given", "consent.benefit_tracking" to "given", "consent.notice_version" to notice.version, "consent.language" to "ur", "consent.method" to "app_tap", "consent.heard" to "read_out"), f)
    }

    @Test
    fun `a form is complete with a name, a mobile or none, an age the board takes and a term`() {
        val f = WorkerForm("Test Mason", "9000000001", age = "34", term = "1y", language = "te", newHere = "yes")
        assertTrue(f.complete)
        assertFalse(f.copy(phone = "").complete); assertTrue(f.copy(phone = "", noPhone = true).complete)
        assertFalse(f.copy(age = "17").complete); assertFalse(f.copy(age = "60").complete); assertFalse(f.copy(term = "").complete); assertFalse(f.copy(name = " ").complete)
        assertEquals(f, WorkerForm.of { k -> f.fields().toMap()[k]?.let { if (k == WorkerForm.PHONE) "+91$it" else it } })
        assertFalse(f.copy(noPhone = true).fields().any { it.first == WorkerForm.PHONE })
    }
}
