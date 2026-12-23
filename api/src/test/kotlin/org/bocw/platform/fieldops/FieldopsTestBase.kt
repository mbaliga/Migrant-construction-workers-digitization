package org.bocw.platform.fieldops

import java.security.KeyPair
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.identity.IdentityTestBase
import org.bocw.platform.identity.JwtService
import org.bocw.shared.canonical.CanonicalJson
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

class MutableClock(@Volatile var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
}

@TestConfiguration
class MutableClockConfig {
    @Bean @Primary
    fun testClock(): MutableClock = MutableClock(Instant.now())
}

/** Seeds for fieldops tests: region, two sites with polygon geofences ~80 km apart, a tech and a device with a generated EC keypair. */
@Import(MutableClockConfig::class)
// the MutableClock import makes this a separate cached Spring context: keep its pool small (one container, max_connections 100)
@TestPropertySource(properties = ["spring.datasource.hikari.maximum-pool-size=5", "spring.datasource.hikari.minimum-idle=1"])
abstract class FieldopsTestBase : IdentityTestBase() {
    @Autowired lateinit var clock: MutableClock
    @Autowired lateinit var jwt: JwtService

    companion object {
        const val LAT_A = 17.3850
        const val LNG_A = 78.4867
        /** ~80.06 km north of A. */
        const val LAT_B = 18.1050
        const val HALF = 0.001 // ~111 m half-width polygons
    }

    class Fx(val region: UUID, val siteA: UUID, val siteB: UUID, val techId: UUID, val employeeCode: String, val deviceId: UUID, val kp: KeyPair)

    fun polygonWkt(lat: Double, lng: Double): String =
        "SRID=4326;POLYGON((${lng - HALF} ${lat - HALF}, ${lng + HALF} ${lat - HALF}, ${lng + HALF} ${lat + HALF}, ${lng - HALF} ${lat + HALF}, ${lng - HALF} ${lat - HALF}))"

    fun newSite(region: UUID, lat: Double, lng: Double?, withFence: Boolean = true): UUID {
        val id = UUID.randomUUID()
        if (withFence) {
            owner.update("INSERT INTO site (id, region_id, name, site_type, geofence) VALUES (?, ?, 'Test site', 'construction site', ST_GeogFromText(?))", id, region, polygonWkt(lat, lng!!))
        } else {
            owner.update("INSERT INTO site (id, region_id, name, site_type) VALUES (?, ?, 'Open site', 'naka')", id, region)
        }
        return id
    }

    fun newDevice(techId: UUID, kp: KeyPair = newEcKeyPair(), revoked: Boolean = false): Pair<UUID, KeyPair> {
        val id = UUID.randomUUID()
        owner.update("INSERT INTO device (id, tech_id, model, public_key, enrolled_at, revoked_at) VALUES (?, ?, 'Pixel', ?, now(), ${if (revoked) "now()" else "NULL"})", id, techId, kp.public.encoded)
        return id to kp
    }

    fun fixture(region: UUID = newRegion()): Fx {
        clock.now = Instant.now()
        val (techId, code) = newTech(region = region)
        val (dev, kp) = newDevice(techId)
        return Fx(region, newSite(region, LAT_A, LNG_A), newSite(region, LAT_B, LNG_A), techId, code, dev, kp)
    }

    fun techToken(techId: UUID, deviceId: UUID?, region: UUID?) = jwt.issue(
        AuthenticatedPrincipal(techId, Role.FIELD_TECH, listOfNotNull(region), org.bocw.platform.identity.RolePermissions.forRole(Role.FIELD_TECH), deviceId),
    ).token

    fun newNonce(): String = UUID.randomUUID().toString().replace("-", "")

    fun payload(
        fx: Fx, at: Instant, lat: Double = LAT_A, lng: Double = LNG_A, accuracy: Double = 10.0, site: UUID = fx.siteA,
        nonce: String = newNonce(), mock: Boolean? = null, tech: UUID = fx.techId, device: UUID = fx.deviceId, event: String? = null,
    ): MutableMap<String, Any?> = linkedMapOf<String, Any?>(
        "tech_id" to tech.toString(), "device_id" to device.toString(), "lat" to lat, "lng" to lng, "accuracy" to accuracy,
        "device_timestamp" to at.toString(), "site_id" to site.toString(), "nonce" to nonce,
    ).also { m -> mock?.let { m["mock_location"] = it }; event?.let { m["event"] = it } }

    /** Request body text with a signature over the canonical form of [payload] made with [kp]. */
    fun body(payload: Map<String, Any?>, kp: KeyPair): String {
        val text = mapper.writeValueAsString(payload)
        return mapper.writeValueAsString(mapOf("payload" to payload, "signature" to sign(kp, CanonicalJson.canonicalBytes(text))))
    }

    fun send(path: String, body: String, token: String): MvcResult =
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body).header("Authorization", "Bearer $token")).andReturn()

    fun checkIn(fx: Fx, p: Map<String, Any?>, kp: KeyPair = fx.kp, token: String = techToken(fx.techId, fx.deviceId, fx.region)) =
        send("/v1/shifts/check-in", body(p, kp), token)

    fun checkOut(fx: Fx, p: Map<String, Any?>, kp: KeyPair = fx.kp, token: String = techToken(fx.techId, fx.deviceId, fx.region)) =
        send("/v1/shifts/check-out", body(p, kp), token)

    fun current(fx: Fx): MvcResult = mvc.perform(get("/v1/shifts/current").header("Authorization", "Bearer ${techToken(fx.techId, fx.deviceId, fx.region)}")).andReturn()

    fun flags(r: MvcResult, node: String = "event"): Set<String> = json(r)[node]["integrity_flags"].map { it.asText() }.toSet()

    fun shiftCount(techId: UUID): Int = owner.queryForObject("SELECT count(*) FROM shift WHERE tech_id = ?", Int::class.java, techId)!!
    fun eventCount(techId: UUID): Int = owner.queryForObject("SELECT count(*) FROM shift_event WHERE tech_id = ?", Int::class.java, techId)!!
    fun auditCount(action: String, techId: UUID, reason: String? = null): Int = owner.queryForObject(
        "SELECT count(*) FROM audit_log WHERE action = ? AND detail->>'tech_id' = ? AND (?::text IS NULL OR reason = ?)", Int::class.java, action, techId.toString(), reason, reason,
    )!!
}
