package org.bocw.platform.enrollment

import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.todayInIndia
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Plan §6.4: GET /v1/workers filters, renewal sort and keyset pagination. */
class WorkerListTest : EnrollmentTestBase() {
    private fun approve(workerId: UUID, renewalDue: LocalDate) {
        owner.update(
            """INSERT INTO enrollment (id, worker_id, board, form_code, membership_term, status, enrolled_on, valid_until, renewal_due_on)
               VALUES (?, ?, 'TS-BOCW', 'XXVII', '1y', 'approved', ?, ?, ?)""",
            UUID.randomUUID(), workerId, todayInIndia(), renewalDue.plusDays(30), renewalDue,
        )
    }

    private fun ids(body: com.fasterxml.jackson.databind.JsonNode) = body["items"].map { it["id"].asText() }

    @Test
    fun `keyset pages over created_at cover every worker once`() {
        val tech = newTechIn()
        val all = (1..5).map { workerId(createWorker(tech)).toString() }
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val params = listOfNotNull("limit" to "2", cursor?.let { "cursor" to it }).toTypedArray()
            val page = get("/v1/workers", tech.token, *params).expect(200).body()
            seen += ids(page)
            cursor = page["next_cursor"]?.takeIf { !it.isNull }?.asText()
            if (cursor != null) assertTrue(page["has_more"].asBoolean())
        } while (cursor != null)
        assertEquals(all.reversed(), seen, "newest first, no gaps, no repeats")
        val first = get("/v1/workers", tech.token, "limit" to "50").expect(200).body()["items"][0]
        assertEquals("tech_typed", first["record_source"].asText())
        assertEquals("invalid_cursor", get("/v1/workers", tech.token, "cursor" to "garbage").expect(400).body()["code"].asText())
        get("/v1/workers", tech.token, "sort" to "full_name").expect(422)
    }

    @Test
    fun `renewal sort lists only approved workers, soonest first, and filters combine`() {
        val tech = newTechIn(); val other = newTechIn(tech.region)
        val a = workerId(createWorker(tech)); val b = workerId(createWorker(tech)); val c = workerId(createWorker(other)); val none = workerId(createWorker(tech))
        approve(a, todayInIndia().plusDays(50)); approve(b, todayInIndia().plusDays(10)); approve(c, todayInIndia().plusDays(30))
        val sorted = get("/v1/workers", tech.token, "sort" to "renewal_due_on").expect(200).body()
        assertEquals(listOf(b, c, a).map { it.toString() }, ids(sorted)); assertFalse(none.toString() in ids(sorted))
        assertEquals(todayInIndia().plusDays(10).toString(), sorted["items"][0]["renewal_due_on"].asText())
        // keyset over the renewal date
        val p1 = get("/v1/workers", tech.token, "sort" to "renewal_due_on", "limit" to "2").expect(200).body()
        val p2 = get("/v1/workers", tech.token, "sort" to "renewal_due_on", "limit" to "2", "cursor" to p1["next_cursor"].asText()).expect(200).body()
        assertEquals(listOf(b, c, a).map { it.toString() }, ids(p1) + ids(p2))
        // filters: renewal_due_before, enrolled_by, site
        assertEquals(listOf(b, c).map { it.toString() }, ids(get("/v1/workers", tech.token, "sort" to "renewal_due_on", "renewal_due_before" to todayInIndia().plusDays(40).toString()).expect(200).body()))
        assertEquals(setOf(a, b, none).map { it.toString() }.toSet(), ids(get("/v1/workers", tech.token, "enrolled_by" to tech.fx.techId.toString()).expect(200).body()).toSet())
        owner.update("UPDATE worker SET current_site_id = ? WHERE id = ?", tech.fx.siteA, a)
        val bySite = get("/v1/workers", tech.token, "site" to tech.fx.siteA.toString()).expect(200).body()
        // whoever has a form on its way, and whoever has died, is not on the list to call on
        owner.update("INSERT INTO enrollment (id, worker_id, board, form_code, membership_term, status) VALUES (gen_random_uuid(), ?, 'TS-BOCWWB', 'TS-FORM-XXVII', '1y', 'submitted')", b)
        owner.update("UPDATE worker SET status = 'deceased' WHERE id = ?", c)
        assertEquals(listOf(a.toString()), ids(get("/v1/workers", tech.token, "sort" to "renewal_due_on").expect(200).body()))
        assertEquals(listOf(a.toString()), ids(bySite)); assertEquals(tech.fx.siteA.toString(), bySite["items"][0]["current_site_id"].asText())
    }
}
