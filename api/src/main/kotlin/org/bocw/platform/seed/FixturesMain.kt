package org.bocw.platform.seed

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.system.exitProcess
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.bocw.platform.identity.JwtKeys
import org.bocw.platform.identity.JwtService
import org.bocw.platform.identity.RolePermissions
import org.bocw.shared.id.Uuid7Generator

/**
 * Load-test fixtures for the seeded dataset: long-lived JWTs (signed with the SAME key the API runs with, BOCW_JWT_PRIVATE_KEY_PEM)
 * and pre-signed `POST /v1/bundles` bodies per tech. Output (git-ignored): loadtest/data/workers.json, loadtest/data/techs.json.
 * Run:  BOCW_JWT_PRIVATE_KEY_PEM=... ./gradlew :api:loadFixtures --args='--workers-sample=500 --techs=50 --bundles-per-tech=200'
 */
fun main(argv: Array<String>) {
    val a = Args(argv)
    val seed = a.long("seed", 42)
    val nWorkers = a.int("workers-sample", 500)
    val nTechs = a.int("techs", 50)
    val perTech = a.int("bundles-per-tech", 200)
    val ttl = Duration.ofHours(a.long("ttl-hours", 6))
    val out = Path.of(a.str("out", "loadtest/data")!!)
    val pem = System.getenv("BOCW_JWT_PRIVATE_KEY_PEM")
    if (pem.isNullOrBlank()) {
        System.err.println("BOCW_JWT_PRIVATE_KEY_PEM must be set to the API's JWT signing key (see loadtest/README.md)")
        exitProcess(2)
    }
    val jwt = JwtService(JwtKeys.load(pem, allowEphemeral = false), System.getenv("JWT_ISSUER") ?: "bocw-platform", ttl, Clock.systemUTC())
    val m = ObjectMapper()
    Files.createDirectories(out)
    DbConfig().connect().use { c ->
        // workers: active ones in blind-index order (a stable pseudo-random sample, index-supported)
        val ws = m.createArrayNode()
        c.prepareStatement("SELECT id FROM worker WHERE status = 'active' AND deleted_at IS NULL ORDER BY phone_bidx LIMIT ?").use { ps ->
            ps.setInt(1, nWorkers)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getObject(1, UUID::class.java)
                    val tok = jwt.issue(AuthenticatedPrincipal(id, Role.WORKER, emptyList(), RolePermissions.forRole(Role.WORKER)))
                    ws.addObject().put("worker_id", id.toString()).put("token", tok.token)
                }
            }
        }
        check(ws.size() > 0) { "no active workers: run the seed first" }
        Files.writeString(out.resolve("workers.json"), m.writeValueAsString(ws))

        val ts = m.createArrayNode()
        val ids = Uuid7Generator()
        c.prepareStatement(
            """SELECT t.id, t.employee_code, t.assigned_region_id, d.id,
                      (SELECT s.id FROM site s WHERE s.region_id = t.assigned_region_id ORDER BY s.id LIMIT 1),
                      (SELECT ST_Y(ST_Centroid(s.geofence::geometry)) FROM site s WHERE s.region_id = t.assigned_region_id ORDER BY s.id LIMIT 1),
                      (SELECT ST_X(ST_Centroid(s.geofence::geometry)) FROM site s WHERE s.region_id = t.assigned_region_id ORDER BY s.id LIMIT 1)
                 FROM field_tech t JOIN device d ON d.tech_id = t.id AND d.revoked_at IS NULL
                WHERE t.status = 'active' ORDER BY t.employee_code LIMIT ?""",
        ).use { ps ->
            ps.setInt(1, nTechs)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val techId = rs.getObject(1, UUID::class.java)
                    val index = rs.getString(2).substringAfterLast('-').toInt() - 1
                    val region = rs.getObject(3, UUID::class.java)
                    val deviceId = rs.getObject(4, UUID::class.java)
                    val siteId = rs.getObject(5, UUID::class.java)
                    val lat = rs.getDouble(6); val lng = rs.getDouble(7)
                    val key = DeviceKeyPair.derive(seed, index)
                    val tok = jwt.issue(AuthenticatedPrincipal(techId, Role.FIELD_TECH, listOf(region), RolePermissions.effective(Role.FIELD_TECH), deviceId))
                    val node = ts.addObject()
                    node.put("tech_id", techId.toString()).put("device_id", deviceId.toString()).put("site_id", siteId.toString())
                        .put("lat", lat).put("lng", lng).put("token", tok.token)
                    val arr = node.putArray("bundles")
                    repeat(perTech) {
                        val scanId = UUID.fromString(ids.next())
                        val sha = "%064x".format(java.math.BigInteger(1, java.security.MessageDigest.getInstance("SHA-256").digest(scanId.toString().toByteArray())))
                        val b = Signed.bundle(
                            key, UUID.fromString(ids.next()), null, null, Instant.now().minusSeconds(60), lat, lng, 9.0,
                            listOf(scanId), listOf(sha), listOf(Triple("worker.trade", "mason", "typed")),
                        )
                        arr.add(b.body)
                    }
                }
            }
        }
        check(ts.size() > 0) { "no active techs with a device: run the seed first" }
        Files.writeString(out.resolve("techs.json"), m.writeValueAsString(ts))
        println("fixtures: ${ws.size()} worker tokens, ${ts.size()} tech sessions x $perTech signed bundles -> $out (tokens valid ${ttl.toHours()}h)")
    }
}
