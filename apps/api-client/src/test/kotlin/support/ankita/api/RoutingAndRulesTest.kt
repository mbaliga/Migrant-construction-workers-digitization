package support.ankita.api

import support.ankita.api.model.EmulationInfo
import support.ankita.api.model.MeResponse
import support.ankita.api.model.Profile
import support.ankita.api.model.SchemeChip
import support.ankita.api.routing.AppKind
import support.ankita.api.routing.Capabilities
import support.ankita.api.routing.RoleRouter
import support.ankita.api.routing.RoomSet
import support.ankita.api.schemes.ChipKind
import support.ankita.api.schemes.SchemeChips
import support.ankita.api.validation.FormRules
import support.ankita.api.validation.NomineeDraft
import support.ankita.api.voice.VoiceIntent
import support.ankita.api.voice.VoiceIntents
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoutingAndRulesTest {
    private val now = Instant.parse("2026-12-09T10:00:00Z")

    @Test
    fun `profile decides the room set`() {
        assertEquals(RoomSet.WorkerRooms, RoleRouter.route(AppKind.WORKER, Profile(uiMode = "worker", role = "worker")))
        assertIs<RoomSet.WrongApp>(RoleRouter.route(AppKind.WORKER, Profile(uiMode = "admin", role = "state_admin")))
        assertIs<RoomSet.WrongApp>(RoleRouter.route(AppKind.FIELD, Profile(uiMode = "worker", role = "worker")))
        val tech = RoleRouter.route(AppKind.FIELD, Profile(uiMode = "field_tech", role = "field_tech"))
        assertIs<RoomSet.TechRooms>(tech)
        val admin = RoleRouter.route(AppKind.FIELD, Profile(uiMode = "admin", role = "state_admin", capabilities = listOf("invite_tech", "emulate_tech")))
        assertIs<RoomSet.AdminRooms>(admin)
        assertTrue(Capabilities.INVITE_TECH in admin.capabilities)
    }

    @Test
    fun `emulation shows tech rooms until it expires`() {
        val p = Profile(uiMode = "field_tech", role = "field_tech", emulation = EmulationInfo(techDisplay = "EMP-7", expiresAt = "2026-12-09T10:09:30Z"))
        val r = RoleRouter.route(AppKind.FIELD, p, now)
        assertIs<RoomSet.EmulatedTechRooms>(r)
        assertEquals("09:30", RoleRouter.countdown(RoleRouter.remaining(r, now)))
        assertEquals(Duration.ZERO, RoleRouter.remaining(r, now.plusSeconds(3600)))
        assertIs<RoomSet.TechRooms>(RoleRouter.route(AppKind.FIELD, p, now.plusSeconds(600)))
    }

    @Test
    fun `fallback profile from auth me mirrors role permissions`() {
        val p = RoleRouter.profileFromMe(MeResponse(sub = "a", role = "district_coordinator", perms = listOf("manage_techs", "run_analytics")))
        assertEquals("admin", p.uiMode)
        assertTrue(p.capabilities.containsAll(listOf("invite_tech", "emulate_tech", "run_analytics", "review_conflicts")))
        assertTrue("override_worker" !in p.capabilities)
        assertEquals("field_tech", RoleRouter.profileFromMe(MeResponse(sub = "t", role = "field_tech")).uiMode)
    }

    private fun chip(code: String, state: String, unlocks: String? = null, renewal: String? = null) =
        SchemeChip(schemeCode = code, name = code, stateChip = state, state = state, unlocksOn = unlocks, renewalDueOn = renewal)

    @Test
    fun `home chips put renewal and claims first and upcoming schemes by date`() {
        val home = SchemeChips.forHome(
            listOf(
                chip("late", "unlocks_on", unlocks = "2027-06-01"),
                chip("none", "not_eligible"),
                chip("soon", "unlocks_on", unlocks = "2027-03-14"),
                chip("act", "active"),
                chip("ren", "renewal_due", renewal = "2027-01-01"),
                chip("cl", "claim_in_progress"),
                chip("odd", "something_new"),
            ),
        )
        assertEquals(listOf("ren", "cl", "act", "soon", "late", "none", "odd"), home.map { it.chip.schemeCode })
        assertEquals(LocalDate.of(2027, 3, 14), home[3].date)
        assertEquals(ChipKind.UNKNOWN, home.last().kind)
    }

    @Test
    fun `money after the worker's death is the family's, and never offered to the worker to claim`() {
        val home = SchemeChips.forHome(listOf(chip("DEATH_NATURAL", "active"), chip("FUNERAL_EXPENSES", "active"), chip("PENSION", "active"), chip("DEATH_ACCIDENTAL", "renewal_due", renewal = "2027-01-01")))
        assertEquals(listOf(ChipKind.RENEWAL_DUE, ChipKind.ACTIVE, ChipKind.FAMILY, ChipKind.FAMILY), home.map { it.kind })
        assertEquals(listOf("PENSION"), home.filter { it.kind == ChipKind.ACTIVE }.map { it.chip.schemeCode })
    }

    @Test
    fun `a claim can be started in the month a card must be renewed`() {
        fun c(code: String, chip: String, state: String = "active") = SchemeChip(schemeCode = code, name = code, stateChip = chip, state = state)
        assertTrue(SchemeChips.canAsk(c("PENSION", "active"))); assertTrue(SchemeChips.canAsk(c("EDU_SCHOLARSHIP", "renewal_due")))
        for (no in listOf(c("DEATH_NATURAL", "renewal_due"), c("PENSION", "claim_in_progress"), c("PENSION", "claimed"), c("PENSION", "not_eligible", "not_eligible"))) assertEquals(false, SchemeChips.canAsk(no), no.toString())
    }

    @Test
    fun `a spoken question is understood in every language of the app`() {
        val claim = listOf("claim", "क्लेम", "క్లెయిమ్", "درخواست", "ଦରଖାସ୍ତ", "ಅರ್ಜಿ", "மனு")
        assertTrue(claim.all { VoiceIntents.match(it) == VoiceIntent.CLAIM_STATUS })
        val school = listOf("school", "स्कूल", "స్కూల్", "اسکول", "ସ୍କୁଲ", "ಶಾಲೆ", "பள்ளி")
        assertTrue(school.all { VoiceIntents.match(it) == VoiceIntent.SCHOLARSHIP })
    }

    @Test
    fun `nominee shares must total exactly 100 using shared-model rules`() {
        val ok = FormRules.nominees(listOf(NomineeDraft("A", "spouse", "33.33"), NomineeDraft("B", "son", "33.33"), NomineeDraft("C", "daughter", "33.34")))
        assertTrue(ok.ok, ok.errors.toString())
        val short = FormRules.nominees(listOf(NomineeDraft("A", "spouse", "60"), NomineeDraft("B", "son", "30")))
        assertEquals(listOf("nominee.shares_sum"), short.errors.map { it.code })
        val thirds = FormRules.nominees(List(3) { NomineeDraft("N$it", "son", "33.33") })
        assertTrue(thirds.errors.any { it.code == "nominee.shares_sum" })
        val bad = FormRules.nominees(listOf(NomineeDraft("A", "spouse", "abc")))
        assertTrue(bad.errors.any { it.code == "nominee.share_format" })
        val minor = FormRules.nominees(listOf(NomineeDraft("A", "son", "100", age = 9)))
        assertEquals(listOf("nominee.guardian_required"), minor.errors.map { it.code })
        val notSpouse = FormRules.nominees(listOf(NomineeDraft("A", "mother", "100")), dependantRelations = listOf("spouse", "son"))
        assertTrue(notSpouse.ok)
        assertEquals(listOf("nominee.not_spouse"), notSpouse.warnings.map { it.code })
        val req = FormRules.toRequests(listOf(NomineeDraft(" A ", "wife", "100")))
        assertEquals("spouse", req.single().relation)
        assertEquals(100.0, req.single().sharePercent)
    }

    @Test
    fun `a new bank account is typed whole and twice, and never into what is left of the old one`() {
        assertTrue(FormRules.accountTyped("", "")); assertTrue(FormRules.accountTyped("00112233445", "00112233445"))
        for ((a, b) in listOf("00112233445" to "", "00112233445" to "00112233446", "12345" to "12345", "******1234" to "******1234")) assertEquals(false, FormRules.accountTyped(a, b), a)
        assertEquals("1234", FormRules.lastDigits("******1234")); assertNull(FormRules.lastDigits(null)); assertNull(FormRules.lastDigits(""))
    }

    @Test
    fun `phone, pin and reason checks`() {
        assertNull(FormRules.phone("+91 90000 00001"))
        assertEquals("+919000000001", FormRules.phoneE164("090000 00001"))
        assertEquals("phone.length", FormRules.phone("12345")?.code)
        assertEquals(listOf(false, true, true, false, true), listOf("900000000", "9000000001", "090000 00001", "9190000000", "+91 90000 00001").map(FormRules::isWholePhone))
        assertEquals("phone.prefix", FormRules.phone("5000000001")?.code)
        assertEquals("pin.too_simple", FormRules.pin("1111"))
        assertEquals("pin.format", FormRules.pin("12a4"))
        assertNull(FormRules.pin("4071"))
        for (known in listOf("2580", "1212", "1947")) assertEquals("pin.too_simple", FormRules.pin(known), "the server refuses it")
        assertEquals("reason.too_short", FormRules.reason("because"))
        assertNull(FormRules.reason("Board office asked to correct trade"))
    }

    @Test
    fun `the date on a card is taken as people write it, and nonsense is not`() {
        val today = java.time.LocalDate.of(2026, 12, 25)
        for ((typed, day) in mapOf("25-12-2026" to "2026-12-25", "5/1/2026" to "2026-01-05", " 05.01.2026 " to "2026-01-05", "26-12-2026" to null, "31-02-2026" to null, "2026-01-05" to null, "5-1-26" to null, "" to null))
            assertEquals(day, support.ankita.api.validation.BoardDate.parse(typed, today), typed)
        assertEquals("05-01-2026", support.ankita.api.validation.BoardDate.write("2026-01-05"))
    }

    @Test
    fun `nobody hears that a card need not be renewed when its date is not known`() {
        val today = LocalDate.of(2026, 12, 25)
        fun form(id: String, status: String, until: String? = null, due: String? = null) = support.ankita.api.model.EnrollmentView(id, "w", "b", "f", membershipTerm = "1y", status = status, validUntil = until, renewalDueOn = due, version = 1)
        fun says(listed: String?, vararg f: support.ankita.api.model.EnrollmentView) = support.ankita.api.validation.CardDates(f.toList(), today).renewal(listed).name
        assertEquals("UNKNOWN", says("approved")); assertEquals("UNKNOWN", says(null)); assertEquals("STATE", says("not_applied")); assertEquals("WAITING", says("waiting", form("1", "submitted")))
        assertEquals("LATER", says("approved", form("1", "approved", "2027-12-24", "2027-11-24")))
        assertEquals("SOON", says("approved", form("1", "approved", "2027-01-04", "2026-12-04")))
        assertEquals("WAITING", says("approved", form("1", "approved", "2027-01-04", "2026-12-04"), form("2", "captured")), "nobody is told to renew a second time")
        assertEquals("OVER", says("lapsed", form("1", "lapsed", "2026-12-01"))); assertEquals("OVER", says("approved", form("1", "approved", "2026-12-24")), "the server has not looked yet today")
        assertEquals("WAITING", says("filled", form("1", "lapsed", "2026-12-01"), form("2", "captured")))
        assertEquals("LATER", says("approved", form("1", "lapsed", "2028-12-01"), form("2", "approved", "2027-12-24", "2027-11-24")), "the card that is approved counts, not the longest date")
    }

    @Test
    fun `voice intents in three languages`() {
        assertEquals(VoiceIntent.SCHOLARSHIP, VoiceIntents.match("When does my scholarship start?"))
        assertEquals(VoiceIntent.CLAIM_STATUS, VoiceIntents.match("मेरा पैसा कब आएगा"))
        assertEquals(VoiceIntent.MY_SCHEMES, VoiceIntents.match("నా పథకాలు ఏమిటి"))
        assertEquals(VoiceIntent.UNKNOWN, VoiceIntents.match("   "))
    }
}
