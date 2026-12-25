package org.bocw.platform.records

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID
import org.bocw.platform.common.AppProperties
import org.bocw.platform.enrollment.EnrollmentTestBase
import org.bocw.platform.identity.MockOtpSender
import org.bocw.platform.identity.OtpSender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.mock.env.MockEnvironment

/** The NGO's records end to end on the made-up workbook: loading, who may sign in as whom, and who sees what. */
class RecordsApiTest : EnrollmentTestBase() {
    @Autowired lateinit var tokens: org.bocw.platform.identity.TokenService
    @Autowired lateinit var importer: RecordsImporter
    @Autowired lateinit var props: AppProperties

    /**
     * The sample people under names, mobiles and numbers of this run only, because the database is shared with the other tests.
     * [n] is five digits: "ALOSMP/2025/01201" becomes "ALOSMP/2025/7<n>1" and so on.
     */
    private class Sheet(val n: String, val shared: String) {
        val letters = n.map { "bcdfghjklm"[it - '0'] }.joinToString("")
        fun reg(digit: Int) = "ALOSMP/2025/$n$digit"
        fun phone(digit: Int) = "+917$n$n".take(12) + digit
        val head = mapOf(1 to "Date of the Camp", 5 to "Community/Site", 6 to "Mandal", 7 to "Filed Worker Name", 8 to "Name of the Worker", 9 to "Mobile No", 10 to "Village",
            11 to "Receipt No", 12 to "Labour Card Approved", 13 to "Registration No", 14 to "Labour card Delivered")
        fun tab(name: String, vararg rows: Map<Int, String?>) = SheetTab(name, listOf(SheetRow(1, head)) + rows.mapIndexed { i, r ->
            SheetRow(i + 2, (mapOf(1 to "45859", 5 to "Site $n", 6 to "Mandal", 7 to "Staff $n", 10 to "Village $n") + r).filterValues { it != null }.mapValues { it.value!! })
        })
        fun hyd(balaiahCard: String = "Pending") = tab(
            "HYD",
            mapOf(8 to "Yadamma $letters", 9 to shared, 11 to "RCP${n}01", 12 to "Yes", 13 to reg(1), 14 to "Yes"),
            mapOf(8 to "Mallesh $letters", 9 to shared, 11 to "RCP${n}02", 12 to "Yes", 13 to reg(2)),
            mapOf(8 to "Balaiah $letters", 9 to null, 11 to null, 12 to balaiahCard, 13 to reg(3)),
            mapOf(8 to "Lakshmi $letters", 9 to phone(4), 11 to "RCP${n}04", 12 to "Yes", 13 to reg(4)),
        )
        fun rr() = tab("RR", mapOf(8 to "Anjaiah $letters", 9 to phone(5), 12 to "Renewal", 13 to reg(5)))
    }

    private fun sheet() = randomPhone().let { Sheet(it.takeLast(5), it) }
    private fun load(s: Sheet, vararg tabs: SheetTab = arrayOf(s.hyd(), s.rr())) = importer.importSample(tabs.toList())
    private fun find(s: Sheet, digit: Int, token: String): UUID? =
        get("/v1/records", token, "registration_no" to s.reg(digit)).expect(200).body()["items"].firstOrNull()?.get("worker_id")?.asText()?.let(UUID::fromString)

    private fun otp(phone: String): String {
        mvc.perform(postJson("/v1/auth/worker/otp/request", mapOf("phone" to phone), ip = "10.77.${phone.takeLast(2).toInt()}.7")).andReturn()
        return MockOtpSender.codeOf(sms.lastTo(phone)!!.message)
    }
    private fun verify(phone: String) = post("/v1/auth/worker/otp/verify", null, mapOf("phone" to phone, "code" to otp(phone)))
    private fun mine(login: JsonNode) = get("/v1/me/record", login["access_token"].asText())

    @Test
    fun `loading twice changes nothing, and a changed line changes one person`() {
        val s = sheet()
        val first = load(s)
        assertEquals(5, first.added); assertEquals(1, first.sharedPhones); assertEquals(1, first.withoutPhone)
        val again = load(s)
        assertEquals(0, again.added); assertEquals(0, again.changed); assertEquals(5, again.unchanged)
        val later = load(s, s.hyd(balaiahCard = "Yes"), s.rr())
        assertEquals(1, later.changed); assertEquals(4, later.unchanged)
        assertEquals("approved", get("/v1/workers/${find(s, 3, superToken())}/record", superToken()).expect(200).body()["card_status"].asText())
    }

    @Test
    fun `names, mobiles and numbers are stored encrypted, and the import does not fill the techs' phones`() {
        val s = sheet()
        load(s)
        val id = find(s, 4, superToken())!!
        val row = owner.queryForMap("SELECT w::text || r::text AS all_columns FROM worker w JOIN camp_record r ON r.worker_id = w.id WHERE w.id = ?", id)["all_columns"].toString()
        fun hex(v: String) = v.toByteArray().joinToString("") { "%02x".format(it) }
        for (secret in listOf("Lakshmi", s.phone(4), s.reg(4), "RCP${s.n}04", "Village ${s.n}")) assertFalse(row.contains(secret) || row.contains(hex(secret)), "stored in the clear")
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM change_log WHERE entity_id = ?", Int::class.java, id))
    }

    @Test
    fun `a worker sees only their own record`() {
        val s = sheet()
        load(s)
        val lakshmi = find(s, 4, superToken())!!
        val login = verify(s.phone(4)).expect(200).body()
        val r = mine(login).expect(200).body()
        assertEquals(lakshmi.toString(), r["worker_id"].asText()); assertEquals(s.reg(4), r["registration_no"].asText())
        assertEquals("approved", r["card_status"].asText()); assertEquals("unknown", r["card_received"].asText(), "a blank in the sheet is not a no")
        assertEquals("Site ${s.n}", r["camps"][0]["site"].asText())
        assertFalse(r["camps"][0].has("field_worker")); assertFalse(r.has("needs_check"))
        val token = login["access_token"].asText()
        val other = find(s, 1, superToken())!!
        get("/v1/workers/$other/record", token).expect(403)
        get("/v1/workers/$lakshmi/record", token).expect(403)
        get("/v1/records", token).expect(403); get("/v1/records/summary", token).expect(403)
        post("/v1/workers/$other/sign-in-code", token).expect(403)
        get("/v1/me/record", hydToken()).expect(403)
        get("/v1/me/record", null).expect(401)
        assertEquals(1, auditCountFor("record.read", lakshmi))
    }

    @Test
    fun `on a shared mobile the code alone opens nothing, and nothing says who else is there`() {
        val s = sheet()
        load(s)
        val first = verify(s.shared).expect(409)
        assertEquals("worker_choice_needed", first.body()["code"].asText()); assertFalse(first.text().contains("access_token"))
        assertFalse(first.text().contains("Yadamma") || first.text().contains("Mallesh"))
        val ticket = first.body()["choice_ticket"].asText()
        fun choose(t: String, digits: String) = post("/v1/auth/worker/otp/choose", null, mapOf("choice_ticket" to t, "last_digits" to digits))
        assertEquals("wrong_digits", choose(ticket, "0000").expect(401).body()["code"].asText())
        val mallesh = choose(ticket, s.reg(2).takeLast(4)).expect(200).body()
        assertEquals(s.reg(2), mine(mallesh).expect(200).body()["registration_no"].asText())
        choose(ticket, s.reg(1).takeLast(4)).expect(401)      // the ticket worked once

        val second = verify(s.shared).expect(409).body()["choice_ticket"].asText()
        repeat(5) { choose(second, "0000").expect(401) }
        assertEquals("invalid_choice_ticket", choose(second, s.reg(1).takeLast(4)).expect(401).body()["code"].asText())

        // with a PIN: the number on the card says whose it is, the shared mobile does not
        val t = mallesh["access_token"].asText()
        post("/v1/auth/worker/pin/set", t, mapOf("pin" to "8264")).let { assertTrue(it.status() in 200..204) }
        post("/v1/auth/worker/pin/login", null, mapOf("phone" to s.shared, "pin" to "8264")).expect(401)
        val again = post("/v1/auth/worker/pin/login", null, mapOf("registration_no" to s.reg(2).lowercase(), "pin" to "8264")).expect(200).body()
        assertEquals(s.reg(2), mine(again).expect(200).body()["registration_no"].asText())
        post("/v1/auth/worker/pin/login", null, mapOf("registration_no" to s.reg(1), "pin" to "8264")).expect(401)
    }

    @Test
    fun `a worker without a mobile signs in once with a code from staff`() {
        val s = sheet()
        load(s)
        val balaiah = find(s, 3, superToken())!!
        val before = post("/v1/workers/$balaiah/sign-in-code", superToken()).expect(201).body()["code"].asText()
        val code = post("/v1/workers/$balaiah/sign-in-code", hydToken()).expect(201).body()["code"].asText()
        assertNotEquals(before, code)
        fun use(c: String) = post("/v1/auth/worker/code/login", null, mapOf("code" to c))
        use(before).expect(401)                                 // a new code cancels the one before
        val lost = tokens.issueNewSession(org.bocw.platform.common.AuthenticatedPrincipal(balaiah, org.bocw.platform.common.Role.WORKER))
        val login = use(code.lowercase().replace("-", " ")).expect(200).body()
        post("/v1/auth/refresh", null, mapOf("refresh_token" to lost.refreshToken)).expect(401)       // the phone they had before
        assertEquals(s.reg(3), mine(login).expect(200).body()["registration_no"].asText())
        use(code).expect(401)
        // the answer got lost on a weak network: the same screen may ask again, and nobody else
        val once = post("/v1/workers/$balaiah/sign-in-code", hydToken()).expect(201).body()["code"].asText()
        fun send(attempt: String) = post("/v1/auth/worker/code/login", null, mapOf("code" to once, "attempt" to attempt))
        send("screen-one-of-this-phone").expect(200)
        assertEquals(balaiah.toString(), send("screen-one-of-this-phone").expect(200).body()["subject"].asText())
        send("screen-of-another-phone").expect(401); use(once).expect(401)
        owner.update("UPDATE worker_signin_code SET used_at = now() - interval '11 minutes' WHERE worker_id = ? AND used_at IS NOT NULL", balaiah)
        send("screen-one-of-this-phone").expect(401)
        post("/v1/workers/$balaiah/sign-in-code", wglToken()).expect(404)     // another district
        assertEquals(3, auditCountFor("worker.sign_in_code", balaiah))
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM worker_signin_code WHERE worker_id = ? AND encode(code_hash, 'escape') LIKE ?", Int::class.java, balaiah, "%$code%"))
    }

    @Test
    fun `staff see their own districts, shortened unless they say why, and every look is logged`() {
        val s = sheet()
        load(s)
        val hyd = hydToken()
        val lakshmi = find(s, 4, hyd)!!
        val anjaiah = find(s, 5, superToken())!!
        assertNull(find(s, 5, hyd), "Rangareddy is not Hyderabad")
        get("/v1/workers/$anjaiah/record", hyd).expect(404)
        assertNull(find(s, 4, wglToken()))
        val short = get("/v1/workers/$lakshmi/record", hyd).expect(200)
        assertTrue(short.body()["masked"].asBoolean())
        for (secret in listOf("Lakshmi", s.phone(4), s.reg(4), "RCP${s.n}04", "Village")) assertFalse(short.text().contains(secret), "shown without a reason")
        val full = get("/v1/workers/$lakshmi/record", hyd, "reason" to "worker is at the desk").expect(200).body()
        assertEquals(s.reg(4), full["registration_no"].asText()); assertEquals("Staff ${s.n}", full["camps"][0]["field_worker"].asText())
        assertEquals(2, auditCountFor("record.read", lakshmi))

        val list = get("/v1/records", hyd, "card_status" to "approved", "limit" to "2").expect(200)
        assertEquals(2, list.body()["items"].size()); assertFalse(list.text().contains(s.letters))
        val next = get("/v1/records", hyd, "card_status" to "approved", "limit" to "2", "after" to list.body()["next_after"].asText()).expect(200).body()
        assertTrue(next["items"].none { a -> list.body()["items"].any { it["worker_id"] == a["worker_id"] } })
        assertTrue(get("/v1/records", superToken(), "phone" to s.shared).expect(200).body()["items"].size() == 2)

        val tech = newTechIn()
        get("/v1/records", tech.token).expect(422)              // a field tech looks one person up, they do not page through a district
        assertEquals(0, get("/v1/records", tech.token, "registration_no" to s.reg(4)).expect(200).body()["items"].size())
        get("/v1/records/summary", tech.token).expect(403)
        val counts = get("/v1/records/summary", hyd).expect(200).body()
        val all = get("/v1/records/summary", superToken()).expect(200).body()
        assertTrue(counts["districts"].single { it["district"]?.asText() == "Hyderabad" }["approved"].asInt() >= 3)
        assertTrue(counts["total"]["workers"].asInt() < all["total"]["workers"].asInt(), "Rangareddy is counted for the head office only")
    }

    @Test
    fun `somebody registered in the app has a record too, and the sheet joins them instead of adding them again`() {
        val s = sheet()
        val tech = newTechIn(hydRegion())
        val id = workerId(createWorker(tech, workerBody(name = "Lakshmi ${s.letters}", phone = s.phone(4))))
        assertEquals("not_applied", get("/v1/workers/$id/record", tech.token).expect(200).body()["card_status"].asText())
        val report = load(s)
        assertEquals(4, report.added); assertEquals(1, report.changed)
        val r = get("/v1/workers/$id/record", tech.token).expect(200).body()
        assertEquals("approved", r["card_status"].asText()); assertEquals("Lakshmi ${s.letters}", r["name"].asText())
        assertEquals("tech_typed", owner.queryForObject("SELECT record_source FROM worker WHERE id = ?", String::class.java, id))
    }

    @Test
    fun `a number that turns up on somebody else stops being a way in`() {
        val s = sheet()
        load(s)
        val lakshmi = find(s, 4, superToken())!!
        load(s, s.tab("HYD", mapOf(8 to "Venkatesh ${s.letters}", 9 to s.phone(8), 12 to "Yes", 13 to s.reg(4))))
        assertNull(find(s, 4, superToken()))
        assertEquals(listOf("registration_clash"), get("/v1/workers/$lakshmi/record", superToken()).expect(200).body()["needs_check"].map { it.asText() })
        post("/v1/auth/worker/pin/login", null, mapOf("registration_no" to s.reg(4), "pin" to "8264")).expect(401)
    }

    @Test
    fun `a number that staff write down opens the record, stays through the next import, and finds the person there`() {
        val s = sheet()
        val tech = newTechIn(hydRegion())
        // enrolled here without a mobile; the tech wrote the number of the card down before the NGO's list came
        val here = workerId(createWorker(tech, workerBody(name = "Balaiah ${s.letters}", phone = null)))
        put("/v1/workers/$here/card-number", tech.token, mapOf("registration_no" to s.reg(3))).expect(409)       // no form yet
        owner.update("INSERT INTO enrollment (id, worker_id, board, form_code, membership_term, status) VALUES (?, ?, 'TS-BOCWWB', 'TS-FORM-XXVII', '1y', 'captured')", UUID.randomUUID(), here)
        assertEquals("filled", get("/v1/workers/$here/record", tech.token).expect(200).body()["card_status"].asText())
        put("/v1/workers/$here/card-number", tech.token, mapOf("registration_no" to s.reg(3))).expect(204)
        val report = load(s)
        assertEquals(4, report.added); assertEquals(1, report.changed, "the line in the list is the same person")
        assertEquals(here, find(s, 3, tech.token))

        // somebody from the list: a typing mistake in the number is put right here, and the next copy of the list does not bring it back
        val lakshmi = find(s, 4, tech.token)!!
        assertEquals("registration_no_in_use", put("/v1/workers/$lakshmi/card-number", tech.token, mapOf("registration_no" to s.reg(2))).expect(409).body()["code"].asText())
        put("/v1/workers/$lakshmi/card-number", tech.token, mapOf("registration_no" to "12")).expect(422)
        put("/v1/workers/$lakshmi/card-number", newTechIn().token, mapOf("registration_no" to s.reg(8))).expect(404)
        put("/v1/workers/$lakshmi/card-number", tech.token, mapOf("registration_no" to s.reg(8).lowercase())).expect(204)
        assertEquals(1, auditCountFor("record.card_number", lakshmi))
        load(s, s.tab("HYD", mapOf(8 to "Lakshmi ${s.letters}", 9 to s.phone(4), 11 to "RCP${s.n}04", 12 to "Pending", 13 to s.reg(4))))
        assertEquals(lakshmi, find(s, 8, tech.token)); assertNull(find(s, 4, tech.token))
        assertEquals("waiting", get("/v1/workers/$lakshmi/record", tech.token).expect(200).body()["card_status"].asText(), "the rest of the line is taken")

        // a mobile that somebody here had alone until now: the report says so, without the number
        val alone = randomPhone(); createWorker(tech, workerBody(name = "Ramulu ${s.letters}", phone = alone))
        val joined = load(s, s.tab("HYD", mapOf(8 to "Saraswathi ${s.letters}", 9 to alone, 12 to "Yes", 13 to s.reg(9))))
        assertEquals(1, joined.findings.count { it.code == "mobile.now_shared" })
    }

    @Test
    fun `for somebody only on the list, staff write down the card with its date, put it right and renew it`() {
        val s = sheet(); load(s)
        val tech = newTechIn(hydRegion()); val balaiah = find(s, 3, tech.token)!!; val today = java.time.LocalDate.now()
        fun card(vararg v: Pair<String, Any>) = put("/v1/workers/$balaiah/card", tech.token, mapOf("registration_no" to s.reg(3)) + v)
        fun record() = get("/v1/workers/$balaiah/record", tech.token).expect(200).body()
        assertEquals("waiting", record()["card_status"].asText())
        // the board approved this one, says the list: "get a card first" would be wrong, only its date is missing
        fun why(digit: Int) = get("/v1/workers/${find(s, digit, tech.token)!!}/case", tech.token).expect(200).body()["benefits"].associate { it["scheme_code"].asText() to it["reason_code"].asText() }
        assertEquals("card_date_missing", why(4)["MATERNITY"]); assertEquals("no_registration", why(3)["MATERNITY"])
        card("approved_on" to today.minusDays(30)).expect(422)                                  // nothing says for how long
        card("approved_on" to today.plusDays(2), "membership_term" to "1y").expect(422)
        put("/v1/workers/$balaiah/card", newTechIn().token, mapOf("registration_no" to s.reg(3), "approved_on" to today, "membership_term" to "1y")).expect(404)
        val first = card("approved_on" to today.minusDays(30), "membership_term" to "1y").expect(200).body()["enrollment"]
        assertEquals("approved", first["status"].asText()); assertEquals("approved", record()["card_status"].asText())
        assertEquals(first["valid_until"].asText(), record()["valid_until"].asText())
        assertEquals("registration_no_in_use", put("/v1/workers/$balaiah/card", tech.token, mapOf("registration_no" to s.reg(2), "approved_on" to today)).expect(409).body()["code"].asText())

        // the year was a slip of the pen: put right, the card is over; put right again, it is good, and nobody has two
        assertEquals("approved", card("approved_on" to today.minusYears(2), "membership_term" to "5y").expect(200).body()["enrollment"]["status"].asText(), "five years, not one")
        owner.update("UPDATE enrollment SET status = 'lapsed', valid_until = ? WHERE worker_id = ?", java.sql.Date.valueOf(today.minusDays(9)), balaiah)
        assertEquals("lapsed", record()["card_status"].asText(), "the list says something older")
        assertEquals("lapsed", card("approved_on" to today.minusYears(2), "membership_term" to "1y").expect(200).body()["enrollment"]["status"].asText())
        assertEquals("approved", card("approved_on" to today.minusDays(300)).expect(200).body()["enrollment"]["status"].asText())
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM enrollment WHERE worker_id = ?", Int::class.java, balaiah))

        // renewed: a new membership, and the old one is history
        assertEquals("enrolled_on.not_newer", card("approved_on" to today.minusDays(300), "renewed" to true).expect(422).body().toString().let { Regex("enrolled_on[.]not_newer").find(it)?.value })
        val next = card("approved_on" to today, "renewed" to true).expect(200).body()["enrollment"]
        assertNotEquals(first["id"].asText(), next["id"].asText())
        assertEquals(listOf("lapsed", "approved"), owner.queryForList("SELECT status FROM enrollment WHERE worker_id = ? ORDER BY enrolled_on", String::class.java, balaiah))
        assertEquals(next["valid_until"].asText(), record()["valid_until"].asText())

        // the next renewal: filled in and not sent, it is on the list to send although the card is still good, also for the tech
        fun onList(status: String) = get("/v1/records?card_status=$status&limit=100", tech.token).expect(200).body()["items"].firstOrNull { it["worker_id"].asText() == balaiah.toString() }
        assertEquals("search.required", get("/v1/records?card_status=approved", tech.token).expect(422).body().toString().let { Regex("search[.]required").find(it)?.value }); org.junit.jupiter.api.Assertions.assertNull(onList("filled"))
        val count = { get("/v1/records/summary", superToken()).expect(200).body()["total"].let { it["to_send"].asInt() to it["waiting"].asInt() } }; val was = count()
        assertEquals("enrollment_exists", post("/v1/workers/$balaiah/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(409).body()["code"].asText(), "too early")
        owner.update("UPDATE enrollment SET renewal_due_on = current_date - 2 WHERE id = ?::uuid", next["id"].asText())
        val form = post("/v1/workers/$balaiah/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(201).body()["enrollment"]
        val row = onList("filled")!!; assertEquals("approved", row["card_status"].asText()); assertEquals("filled", row["form_on_its_way"].asText()); assertEquals(was.first + 1, count().first)
        // it is not going after all: off the list, and a new one can be made
        delete("/v1/enrollments/${form["id"].asText()}", tech.token).expect(422)
        delete("/v1/enrollments/${form["id"].asText()}", tech.token, "reason" to "changed their mind").expect(204)
        org.junit.jupiter.api.Assertions.assertNull(onList("filled")); assertEquals(was, count())
        val sent = post("/v1/workers/$balaiah/enrollments", tech.token, mapOf("membership_term" to "1y")).expect(201).body()["enrollment"]["id"].asText()
        owner.update("UPDATE enrollment SET status = 'submitted' WHERE id = ?", UUID.fromString(sent))
        org.junit.jupiter.api.Assertions.assertNull(onList("filled")); assertEquals(was.first to was.second + 1, count())
        // the board says no to a new form, and the list still has a good card: nobody is told that they have none
        owner.update("UPDATE enrollment SET status = 'rejected' WHERE worker_id = ?", balaiah); owner.update("UPDATE camp_record SET card_status = 'approved' WHERE worker_id = ?", balaiah)
        assertEquals("approved", record()["card_status"].asText())
        owner.update("UPDATE camp_record SET card_status = 'not_approved' WHERE worker_id = ?", balaiah); assertEquals("rejected", record()["card_status"].asText())
        owner.update("UPDATE enrollment SET status = 'submitted' WHERE id = ?", UUID.fromString(sent))
        assertEquals("form_sent_already", delete("/v1/enrollments/$sent", tech.token, "reason" to "too late").expect(409).body()["code"].asText())
    }

    @Test
    fun `the number from the card is on the list as well, and somebody else's line does not take it away`() {
        val s = sheet(); load(s)
        val tech = newTechIn(hydRegion()); val balaiah = find(s, 3, tech.token)!!
        put("/v1/workers/$balaiah/card", tech.token, mapOf("registration_no" to s.reg(9), "approved_on" to java.time.LocalDate.now().minusDays(20), "membership_term" to "1y")).expect(200)
        assertNull(find(s, 3, tech.token), "the wrong number no longer finds them"); assertEquals(balaiah, find(s, 9, tech.token))
        // the next copy of the list has the number that staff read off the card on another person
        val report = load(s, s.tab("HYD", mapOf(8 to "Venkatesh ${s.letters}", 9 to s.phone(8), 12 to "Yes", 13 to s.reg(9))))
        assertEquals(1, report.findings.count { it.code == "registration.kept_by_staff" })
        assertEquals(balaiah, find(s, 9, tech.token))
        assertFalse(get("/v1/workers/$balaiah/record", superToken()).expect(200).body()["needs_check"].map { it.asText() }.contains("registration_clash"))
        val other = get("/v1/records", superToken(), "phone" to s.phone(8)).expect(200).body()["items"].single()
        assertEquals(listOf("registration_clash"), other["needs_check"].map { it.asText() })
    }

    @Test
    fun `a number that does not fit the pattern opens the record all the same, but never two`() {
        val s = sheet()
        load(s, s.tab("HYD", mapOf(8 to "Yadagiri ${s.letters}", 9 to s.phone(6), 12 to "Yes", 13 to "TG-${s.n}-OLD"), mapOf(8 to "Narsimha ${s.letters}", 9 to s.phone(7), 12 to "Yes", 13 to "KX ${s.n}77"),
            mapOf(8 to "Saraswathi ${s.letters}", 9 to s.phone(8), 12 to "Yes", 13 to "kx-${s.n}77")))
        fun by(no: String) = get("/v1/records", superToken(), "registration_no" to no).expect(200).body()["items"]
        assertEquals(1, by("tg ${s.n} old").size())
        assertEquals(0, by("KX${s.n}77").size(), "two people have it: it proves nothing about either")
        val one = UUID.fromString(by("TG${s.n}OLD")[0]["worker_id"].asText())
        assertTrue(get("/v1/workers/$one/record", superToken()).expect(200).body()["needs_check"].map { it.asText() }.contains("registration_odd"))
        assertEquals(1, load(s, s.tab("HYD", mapOf(8 to "Yadagiri ${s.letters}", 9 to s.phone(6), 12 to "Yes", 13 to "TG-${s.n}-OLD"))).unchanged)
    }

    @Test
    fun `a hidden record gives its card number up to whoever has the card`() {
        val s = sheet(); load(s)
        val tech = newTechIn(hydRegion()); val balaiah = find(s, 3, tech.token)!!; val lakshmi = find(s, 4, tech.token)!!
        delete("/v1/workers/$balaiah", tech.token, "reason" to "listed twice").expect(204)
        put("/v1/workers/$lakshmi/card-number", tech.token, mapOf("registration_no" to s.reg(3))).expect(204)
        assertEquals(lakshmi, find(s, 3, tech.token))
        val back = post("/v1/admin/workers/$balaiah/restore", superToken(), emptyMap<String, Any>()).expect(200).body()
        assertTrue(back["number_taken"].asBoolean(), back.toString())
        assertEquals(lakshmi, find(s, 3, tech.token), "still one person with this number")
        assertTrue(get("/v1/workers/$balaiah/record", superToken()).expect(200).body()["needs_check"].map { it.asText() }.contains("registration_clash"))

        // the same when it was written down with the card's date, which is on a form and not on the list
        val mallesh = find(s, 2, tech.token)!!
        delete("/v1/workers/$mallesh", tech.token, "reason" to "listed twice").expect(204)
        put("/v1/workers/$balaiah/card", tech.token, mapOf("registration_no" to s.reg(2), "approved_on" to java.time.LocalDate.now().minusDays(9), "membership_term" to "5y")).expect(200)
        assertTrue(post("/v1/admin/workers/$mallesh/restore", superToken(), emptyMap<String, Any>()).expect(200).body()["number_taken"].asBoolean())
        assertEquals(balaiah, find(s, 2, tech.token), "still one person with this number")
    }

    @Test
    fun `an erased worker does not come back with the next copy of the sheet`() {
        val s = sheet()
        load(s)
        val lakshmi = find(s, 4, superToken())!!
        twoChecks(lakshmi)
        post("/v1/admin/workers/$lakshmi/erase", superToken(), mapOf("reason" to "asked to be removed")).expect(200)
        val left = owner.queryForMap("SELECT * FROM camp_record WHERE worker_id = ?", lakshmi)
        for (c in listOf("registration_no_enc", "registration_bidx", "receipt_no_enc", "village_enc", "person_key")) assertNull(left[c], c)
        assertEquals(0, owner.queryForObject("SELECT count(*) FROM camp_visit WHERE worker_id = ?", Int::class.java, lakshmi))
        val again = load(s)
        assertEquals(0, again.added); assertEquals(1, again.skipped); assertNull(find(s, 4, superToken()))
        assertTrue(again.findings.any { it.code == "removed_earlier" })
    }

    @Test
    fun `somebody without a card number stays one person when the mobile is filled in, changed, or put right by staff first`() {
        val s = sheet(); val tech = newTechIn(hydRegion())
        fun line(phone: String?, village: String = "Village ${s.n}") = mapOf(8 to "Chandraiah ${s.letters}", 9 to phone, 10 to village, 12 to "Pending")
        fun with(phone: String) = get("/v1/records", superToken(), "phone" to phone).expect(200).body()["items"].map { UUID.fromString(it["worker_id"].asText()) }
        assertEquals(1, load(s, s.tab("HYD", line(null))).added)
        load(s, s.tab("HYD", line(s.phone(6)))).let { assertEquals(0, it.added); assertEquals(1, it.changed) }
        val id = with(s.phone(6)).single()
        assertNull(owner.queryForObject("SELECT preferred_language FROM worker WHERE id = ?", String::class.java, id)); consent(tech, id, "benefit_tracking").expect(201)
        assertEquals("te", owner.queryForObject("SELECT preferred_language FROM worker WHERE id = ?", String::class.java, id), "their SMS come in the language they said yes in")
        tokens.issueNewSession(org.bocw.platform.common.AuthenticatedPrincipal(id, org.bocw.platform.common.Role.WORKER))
        load(s, s.tab("HYD", line(s.phone(7)))).let { assertEquals(0, it.added); assertEquals(1, it.changed) }
        assertEquals(listOf(id), with(s.phone(7))); assertEquals(0, owner.queryForObject("SELECT count(*) FROM refresh_token WHERE subject_id = ? AND revoked_at IS NULL", Int::class.java, id), "the old phone is out")
        // staff first, then the list; and in the list the village is written in another way
        put("/v1/workers/$id/case/phone", tech.token, mapOf("phone" to s.phone(8))).expect(204)
        load(s, s.tab("HYD", line(s.phone(8), village = "V. ${s.n}"))).let { assertEquals(0, it.added); assertEquals(1, it.changed) }
        assertEquals(listOf(id), with(s.phone(8)))
        // another person of that name at that camp, each with a mobile of their own, is another person, and stays one
        val two = s.tab("HYD", line(s.phone(8)), line(s.phone(9)))
        assertEquals(1, load(s, two).added); load(s, two).let { assertEquals(0, it.added); assertEquals(2, it.unchanged) }
        // both have a new mobile: nobody can tell who is who, so the report says it
        load(s, s.tab("HYD", line(s.phone(1)), line(s.phone(2)))).let { r -> assertEquals(2, r.added); assertEquals(2, r.findings.count { it.code == "maybe_here_already" }) }
    }

    @Test
    fun `an erased worker does not come back with a new mobile either`() {
        val s = sheet()
        fun line(phone: String) = s.tab("HYD", mapOf(8 to "Chandraiah ${s.letters}", 9 to phone, 12 to "Pending"))
        load(s, line(s.phone(6)))
        val id = UUID.fromString(get("/v1/records", superToken(), "phone" to s.phone(6)).expect(200).body()["items"].single()["worker_id"].asText())
        twoChecks(id); post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "asked to be removed")).expect(200)
        assertEquals("{}", owner.queryForObject("SELECT person_keys::text FROM camp_record WHERE worker_id = ?", String::class.java, id))
        // with a second camp whose day cannot be read
        load(s, s.tab("HYD", mapOf(8 to "Chandraiah ${s.letters}", 9 to s.phone(8), 1 to "some day", 12 to "Pending"), mapOf(8 to "Chandraiah ${s.letters}", 9 to s.phone(8), 12 to "Pending")))
            .let { assertEquals(0, it.added); assertTrue(it.findings.any { f -> f.code == "maybe_removed_earlier" }) }
        for ((phone, why) in listOf(6 to "removed_earlier", 7 to "maybe_removed_earlier")) load(s, line(s.phone(phone))).let { assertEquals(0, it.added); assertEquals(1, it.skipped); assertEquals(listOf(why), it.findings.map { f -> f.code }) }
    }

    @Test
    fun `a line that says little about somebody who was erased is left out all the same`() {
        val s = sheet()
        fun line(phone: Int) = s.tab("HYD", mapOf(8 to "Pochaiah ${s.letters}", 9 to s.phone(phone), 10 to null, 12 to "Pending"))
        load(s, line(6)); val id = UUID.fromString(get("/v1/records", superToken(), "phone" to s.phone(6)).expect(200).body()["items"].single()["worker_id"].asText())
        twoChecks(id); post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "asked to be removed")).expect(200)
        // no village, but the day and the site
        load(s, line(7)).let { assertEquals(0, it.added); assertTrue(it.findings.any { f -> f.code == "maybe_removed_earlier" }) }
    }

    @Test
    fun `where only the name and the district are left, somebody is added and the report says that this name was erased`() {
        val s = sheet()
        fun line(phone: Int) = s.tab("HYD", mapOf(8 to "Pochaiah ${s.letters}", 9 to s.phone(phone), 10 to null, 1 to null, 5 to null, 12 to "Pending"))
        load(s, line(6)); val id = UUID.fromString(get("/v1/records", superToken(), "phone" to s.phone(6)).expect(200).body()["items"].single()["worker_id"].asText())
        twoChecks(id); post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "asked to be removed")).expect(200)
        load(s, line(7)).let { assertEquals(1, it.added); assertTrue(it.findings.any { f -> f.code == "added_but_name_was_removed" }) }
        load(s, line(7)).let { assertEquals(1, it.unchanged) }
    }

    @Test
    fun `an erased person whose village is written in another way, or who never was on the list, does not come back unseen`() {
        val s = sheet(); val tech = newTechIn(hydRegion())
        fun line(phone: Int, village: String?) = s.tab("HYD", mapOf(8 to "Pochaiah ${s.letters}", 9 to s.phone(phone), 10 to village, 12 to "Pending"))
        load(s, line(6, "Village ${s.n}")); val id = UUID.fromString(get("/v1/records", superToken(), "phone" to s.phone(6)).expect(200).body()["items"].single()["worker_id"].asText())
        twoChecks(id); post("/v1/admin/workers/$id/erase", superToken(), mapOf("reason" to "asked to be removed")).expect(200)
        for ((phone, village) in listOf(7 to null, 8 to "V. ${s.n}")) load(s, line(phone, village)).let { assertEquals(1, it.added); assertTrue(it.findings.any { f -> f.code == "added_but_name_was_removed" }) }
        // enrolled in the app, then erased, then on a copy of the list: with the same mobile left out, with another one named
        val app = workerId(createWorker(tech, workerBody("Sayanna ${s.letters}", s.phone(1))))
        owner.update("UPDATE worker SET phone_bidx = NULL WHERE id = ?", app)      // as it is for a hidden record, and after a restore
        twoChecks(app); post("/v1/admin/workers/$app/erase", superToken(), mapOf("reason" to "asked to be removed")).expect(200)
        fun sayanna(phone: Int) = s.tab("HYD", mapOf(8 to "Sayanna ${s.letters}", 9 to s.phone(phone), 12 to "Pending"))
        load(s, sayanna(1)).let { assertEquals(0, it.added); assertTrue(it.findings.any { f -> f.code == "removed_earlier" }) }
        load(s, sayanna(2)).let { assertEquals(1, it.added); assertTrue(it.findings.any { f -> f.code == "added_but_name_was_removed" }) }
        // they enrol again by their own wish: what the list says goes to the record they have now
        val back = workerId(createWorker(tech, workerBody("Sayanna ${s.letters}", s.phone(1))))
        load(s, sayanna(1)).let { assertEquals(0, it.added); assertEquals(1, it.changed); assertTrue(it.findings.none { f -> "removed" in f.code }) }
        assertEquals(1, owner.queryForObject("SELECT count(*) FROM camp_record WHERE worker_id = ?", Int::class.java, back))
        // the mobile of somebody who was erased, under another name
        load(s, s.tab("HYD", mapOf(8 to "Narsaiah ${s.letters}", 9 to s.phone(1), 12 to "Pending"))).let { assertEquals(1, it.added); assertTrue(it.findings.any { f -> f.code == "added_but_mobile_was_removed" }) }
    }

    @Test
    fun `a hidden record does not hold up the import when the person has another one, and a relative does not get their line`() {
        val s = sheet(); val tech = newTechIn(hydRegion())
        fun line(phone: Int, name: String = "Ramesh Kumar ${s.letters}", card: Int = 6) = s.tab("HYD", mapOf(8 to name, 9 to s.phone(phone), 12 to "Yes", 13 to s.reg(card)))
        load(s, line(6)); val twice = find(s, 6, superToken())!!
        delete("/v1/workers/$twice", tech.token, "reason" to "entered twice").expect(204)
        val kept = workerId(createWorker(tech, workerBody("Ramesh Kumar ${s.letters}", s.phone(6))))
        load(s, line(6)).let { assertEquals(0, it.added); assertEquals(1, it.changed) }; assertEquals(kept, find(s, 6, superToken()))
        load(s, line(6)).let { assertEquals(1, it.unchanged) }
        // the same with somebody of a similar name on that phone: the line is left out
        load(s, line(7, card = 7)); val hidden = find(s, 7, superToken())!!
        delete("/v1/workers/$hidden", tech.token, "reason" to "entered twice").expect(204)
        createWorker(tech, workerBody("Rajesh Kumar ${s.letters}", s.phone(7)))
        load(s, line(7, card = 7)).let { assertEquals(1, it.skipped); assertTrue(it.findings.any { f -> f.code == "removed_but_similar_in_use" }) }
    }

    @Test
    fun `whoever is hidden is not added again, and whoever is not hidden gets their line`() {
        val s = sheet(); val tech = newTechIn(hydRegion())
        fun one(name: String, phone: Int, card: Int?) = mapOf(8 to "$name ${s.letters}", 9 to s.phone(phone), 12 to "Yes", 13 to card?.let(s::reg))
        // enrolled in the app and hidden: the same mobile is left out, another one is named
        val app = workerId(createWorker(tech, workerBody("Odelu ${s.letters}", s.phone(6))))
        delete("/v1/workers/$app", tech.token, "reason" to "the family asked").expect(204)
        load(s, s.tab("HYD", one("Odelu", 6, null))).let { assertEquals(1, it.skipped); assertTrue(it.findings.any { f -> f.code == "removed_earlier" }) }
        load(s, s.tab("HYD", one("Odelu", 7, null))).let { assertEquals(1, it.added); assertTrue(it.findings.any { f -> f.code == "added_but_name_was_removed" }) }
        // their name written in another way is a guess, another name on that mobile is somebody to ask about
        load(s, s.tab("HYD", one("Odellu", 6, null))).let { assertEquals(1, it.skipped); assertTrue(it.findings.any { f -> f.code == "maybe_removed_earlier" }) }
        load(s, s.tab("HYD", one("Kanakamma", 6, null))).let { assertEquals(1, it.added); assertTrue(it.findings.any { f -> f.code == "added_but_mobile_was_removed" }) }
        // the number was on the wrong person, who is hidden: it goes to whoever has it now, somebody new or somebody from the list
        load(s, s.tab("HYD", one("Bhaskar", 8, 8), one("Venkati", 9, 9)))
        for (card in listOf(8, 9)) delete("/v1/workers/${find(s, card, superToken())!!}", tech.token, "reason" to "wrong name").expect(204)
        load(s, s.tab("HYD", one("Saidulu", 1, null)))
        load(s, s.tab("HYD", one("Kistaiah", 2, 8), one("Saidulu", 1, 9))).let { assertEquals(1, it.added); assertEquals(1, it.changed); assertEquals(0, it.skipped); assertTrue(it.findings.any { f -> f.code == "added_but_card_was_removed" }) }
        assertNotNull(find(s, 8, superToken())); assertNotNull(find(s, 9, superToken()))
    }

    @Test
    fun `a card number that staff wrote down does not stop the import when another line has it too`() {
        val s = sheet(); val tech = newTechIn(hydRegion())
        fun one(name: String, phone: Int, card: Int?) = mapOf(8 to "$name ${s.letters}", 9 to s.phone(phone), 12 to "Yes", 13 to card?.let(s::reg))
        load(s, s.tab("HYD", one("Bhaskar", 6, null)))
        val id = UUID.fromString(get("/v1/records", superToken(), "phone" to s.phone(6)).expect(200).body()["items"].single()["worker_id"].asText())
        put("/v1/workers/$id/card-number", tech.token, mapOf("registration_no" to s.reg(6))).expect(204)
        load(s, s.tab("HYD", one("Bhaskar", 6, null), one("Venkati", 7, 6), one("Saidulu", 8, 8))).let {
            assertEquals(2, it.added); assertTrue(it.findings.any { f -> f.code == "registration.kept_by_staff" }); assertTrue(it.findings.none { f -> f.code == "line_not_loaded" })
        }
        assertEquals(id, find(s, 6, superToken()))
    }

    @Test
    fun `the report says where, never who`() {
        val s = sheet()
        val report = load(s, s.hyd(), s.tab("RR", mapOf(8 to "Anjaiah ${s.letters}", 9 to "12345", 1 to "some day", 13 to s.reg(5))))
        assertEquals("sheet_line,what", report.csv().lines().first())
        assertTrue(report.csv().contains("RR!2,mobile.unusable")); assertTrue(report.csv().contains("RR!2,date.unreadable"))
        for (secret in listOf(s.letters, s.n, s.shared, "12345", "some day")) assertFalse((report.csv() + report.text()).contains(secret))
    }

    private fun hydRegion(): UUID = org.bocw.platform.identity.AdminDemo.HYD

    // ------------------------------------------------------------------ real records stay out until everything is in place

    private val realSender = object : OtpSender { override fun send(phone: String, message: String) = Unit }
    private fun env(vararg profiles: String) = MockEnvironment().apply { setActiveProfiles(*profiles) }
    private fun plain() = AppProperties.Identity(devAdminLogin = AppProperties.DevAdminLogin(enabled = false))

    @Test
    fun `real records are refused on a test server, without SMS codes, and without the NGO's approval`() {
        assertThrows(ImportRefused::class.java) { importer.importReal(SampleSheet.tabs(today()), "Someone at the NGO") }
        val good = props.copy(identity = plain())
        fun refused(profile: String, p: AppProperties, sender: OtpSender, approval: String?) =
            assertThrows(ImportRefused::class.java) { ImportGuard(env(profile), p, sender).real(approval) }.message!!
        assertTrue(refused("beta", good, realSender, "Someone").contains("test server"))
        assertTrue(refused("prod", good, sms, "Someone").contains("SMS"))
        assertTrue(refused("prod", good, realSender, " ").contains("approved"))
        assertTrue(refused("prod", props.copy(identity = plain().copy(testerOtp = "123456")), realSender, "Someone").contains("tester code"))
        assertTrue(refused("prod", props, realSender, "Someone").contains("password login"))
        ImportGuard(env("prod"), good, realSender).real("Someone at the NGO")
        assertThrows(ImportRefused::class.java) { ImportGuard(env("prod"), good, realSender).sample() }
    }
}
