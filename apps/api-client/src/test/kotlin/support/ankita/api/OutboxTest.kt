package support.ankita.api

import kotlinx.coroutines.runBlocking
import support.ankita.api.http.ApiException
import support.ankita.api.http.OfflineException
import support.ankita.api.http.Problem
import support.ankita.api.http.SessionExpiredException
import support.ankita.api.model.ShiftDto
import support.ankita.api.sync.InMemoryOutboxStore
import support.ankita.api.sync.OpenShift
import support.ankita.api.sync.OutItem
import support.ankita.api.sync.Outbox
import support.ankita.api.sync.ShiftMemory
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutboxTest {
    private val box = Outbox(InMemoryOutboxStore())
    private fun item(id: String, kind: String, site: String? = null) = OutItem(id, kind, "{\"n\":\"$id\"}", "2026-12-25T0${id.last()}:00:00Z", siteId = site)
    private fun no(status: Int, code: String? = null) = ApiException(status, Problem(code = code))

    /** Sends with one answer for each id; everything not named is accepted. */
    private fun flush(vararg answers: Pair<String, Exception>): List<String> = runBlocking {
        val sent = ArrayList<String>()
        val map = answers.toMap()
        box.flush { i ->
            map[i.id]?.let { throw it }
            sent += i.id
        }
        sent
    }

    @Test
    fun `a refused check-in is set aside and the forms after it are sent`() {
        box.add(item("in1", OutItem.CHECK_IN, "s1")); box.add(item("form2", OutItem.FORM)); box.add(item("form3", OutItem.FORM))
        assertEquals(listOf("form2", "form3"), flush("in1" to no(409, "shift_already_open")))
        assertTrue(box.waiting().isEmpty())
        assertEquals("shift_already_open", box.refused().single().refused)
        assertEquals("{\"n\":\"in1\"}", box.refused().single().body, "kept as it was signed")
        // it is not tried again, and only the tech takes it off
        assertEquals(emptyList(), flush())
        box.remove("in1")
        assertTrue(box.all().isEmpty())
    }

    @Test
    fun `a refused form does not stop the next one, a busy server does not lose anything`() {
        box.add(item("form1", OutItem.FORM)); box.add(item("form2", OutItem.FORM)); box.add(item("form3", OutItem.FORM))
        assertEquals(listOf("form3"), flush("form1" to no(422, "validation_failed"), "form2" to no(503)))
        assertEquals(listOf("form2"), box.waiting().map { it.id })
        assertEquals(listOf("form2"), flush())
        assertEquals(listOf("form1"), box.all().map { it.id })
    }

    @Test
    fun `a check-out never overtakes the check-in before it`() {
        box.add(item("in1", OutItem.CHECK_IN, "s1")); box.add(item("form2", OutItem.FORM)); box.add(item("out3", OutItem.CHECK_OUT, "s1"))
        assertEquals(listOf("form2"), flush("in1" to no(500)))
        assertEquals(listOf("in1", "out3"), box.waiting().map { it.id })
        assertEquals(listOf("in1", "out3"), flush())
    }

    @Test
    fun `without signal or session everything stays and the caller hears about it`() {
        box.add(item("form1", OutItem.FORM)); box.add(item("form2", OutItem.FORM))
        assertFailsWith<OfflineException> { flush("form1" to OfflineException(IOException())) }
        assertFailsWith<SessionExpiredException> { flush("form1" to SessionExpiredException()) }
        assertEquals(listOf("form1", "form2"), box.waiting().map { it.id })
        // an ended session or a limit is not the item's fault
        for (s in listOf(401, 408, 425, 429, 500, 503)) assertTrue(!Outbox.forGood(s), "$s")
        for (s in listOf(400, 403, 404, 409, 422)) assertTrue(Outbox.forGood(s), "$s")
    }

    @Test
    fun `the shift is remembered without signal, with what this phone has not sent yet`() {
        val open = ShiftDto(id = "1", techId = "t", siteId = "s1", status = "open", checkInAt = "2026-12-25T03:00:00Z")
        val known = ShiftMemory.of(open)
        assertEquals(OpenShift("2026-12-25T03:00:00Z", "s1"), known)
        assertNull(ShiftMemory.of(open.copy(checkOutAt = "2026-12-25T09:00:00Z"))); assertNull(ShiftMemory.of(null))
        assertEquals(known, ShiftMemory.now(known, emptyList()), "checked in before the signal went")
        val out = item("out5", OutItem.CHECK_OUT, "s1")
        assertNull(ShiftMemory.now(known, listOf(out)), "checked out without signal")
        val next = item("in6", OutItem.CHECK_IN, "s2")
        assertEquals(OpenShift(next.createdAt, "s2"), ShiftMemory.now(known, listOf(out, next)), "and in again at another site")
        assertEquals(known, ShiftMemory.now(known, listOf(out.copy(refused = "site_mismatch"))), "a refused check-out ended nothing")
    }
}
