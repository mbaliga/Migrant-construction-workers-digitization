package org.bocw.platform.db

import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import org.bocw.platform.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationsAndRlsTest : PostgresTestBase() {

    private val regionA = UUID.randomUUID()
    private val regionB = UUID.randomUUID()
    private val workerA = UUID.randomUUID()
    private val workerB = UUID.randomUUID()
    private val techA = UUID.randomUUID()
    private val deviceA = UUID.randomUUID()
    private val bundleA = UUID.randomUUID()
    private val bundleB = UUID.randomUUID()

    @BeforeAll
    fun seed() {
        ownerConnection().use { c ->
            c.autoCommit = true
            exec(c, "INSERT INTO region(id, state, district) VALUES ('$regionA','TS','A'), ('$regionB','TS','B')")
            exec(c, "INSERT INTO worker(id, region_id, full_name_enc, status, phone_bidx) VALUES " +
                "('$workerA','$regionA','\\x01','draft','\\xa1'::bytea), ('$workerB','$regionB','\\x02','draft','\\xb2'::bytea)")
            exec(c, "INSERT INTO dependant(id, worker_id, full_name_enc, relation, captured_on) " +
                "VALUES (gen_random_uuid(),'$workerA','\\x03','spouse', current_date), (gen_random_uuid(),'$workerB','\\x04','spouse', current_date)")
            exec(c, "INSERT INTO field_tech(id, employee_code, full_name, role, status) VALUES ('$techA','E-${techA}','Tech','field_tech','active')")
            exec(c, "INSERT INTO device(id, tech_id, public_key) VALUES ('$deviceA','$techA','\\x00')")
            exec(c, "INSERT INTO capture_bundle(id, tech_id, device_id, region_id, captured_at, payload_hash, signature, review_status) VALUES " +
                "('$bundleA','$techA','$deviceA','$regionA', now(), '\\x00','\\x00','pending'), ('$bundleB','$techA','$deviceA','$regionB', now(), '\\x00','\\x00','pending')")
            exec(c, "INSERT INTO field_value(id, bundle_id, field_key, source) VALUES (gen_random_uuid(),'$bundleA','worker.full_name','ocr'), (gen_random_uuid(),'$bundleB','worker.full_name','ocr')")
        }
    }

    private fun exec(c: Connection, sql: String) = c.createStatement().use { it.execute(sql) }

    private fun count(c: Connection, sql: String): Int =
        c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getInt(1) } }

    private fun ids(c: Connection) = "'$workerA','$workerB'"

    @Test
    fun `migrations apply and extensions and tables exist`() {
        ownerConnection().use { c ->
            assertEquals(2, count(c, "SELECT count(*) FROM pg_extension WHERE extname IN ('postgis','pgcrypto')"))
            val expected = listOf(
                "region", "site", "field_tech", "device", "shift", "tech_daily_metrics", "performance_review", "worker",
                "dependant", "nominee", "data_key", "enrollment", "scheme", "scheme_rule", "eligibility", "claim",
                "capture_bundle", "document_scan", "voice_note", "field_value", "consent", "audit_log", "job",
                "worker_pin", "otp_challenge", "change_log", "conflict_review", "admin_user",
            )
            expected.forEach { t ->
                assertEquals(1, count(c, "SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_name='$t'"), "table $t")
            }
            assertEquals(1, count(c, "SELECT count(*) FROM information_schema.schemata WHERE schema_name='analytics'"))
            assertTrue(count(c, "SELECT count(*) FROM pg_inherits WHERE inhparent='audit_log'::regclass") >= 36)
        }
    }

    @Test
    fun `app role is neither superuser nor bypasses rls`() {
        ownerConnection().use { c ->
            assertEquals(1, count(c, "SELECT count(*) FROM pg_roles WHERE rolname='bocw_app' AND NOT rolsuper AND NOT rolbypassrls"))
            assertEquals(12, count(c, "SELECT count(*) FROM pg_class WHERE relrowsecurity AND relforcerowsecurity AND relname IN " +
                "('worker','dependant','nominee','enrollment','capture_bundle','document_scan','voice_note','field_value','claim','shift','eligibility','consent')"))
        }
    }

    @Test
    fun `phone_bidx is unique`() {
        ownerConnection().use { c ->
            assertThrows(SQLException::class.java) {
                exec(c, "INSERT INTO worker(id, region_id, full_name_enc, status, phone_bidx) VALUES ('${UUID.randomUUID()}','$regionA','\\x01','draft','\\xa1'::bytea)")
            }
        }
    }

    @Test
    fun `bocw_app can append to audit_log but cannot update or delete`() {
        withRls("system") { c ->
            exec(c, "INSERT INTO audit_log(actor_type, action, entity) VALUES ('system','view','worker')")
            assertTrue(count(c, "SELECT count(*) FROM audit_log WHERE entity='worker'") >= 1)
        }
        for (sql in listOf("UPDATE audit_log SET reason='x'", "DELETE FROM audit_log", "TRUNCATE audit_log")) {
            val ex = assertThrows(SQLException::class.java, { appConnection().use { c -> exec(c, sql) } }, sql)
            assertEquals("42501", ex.sqlState, sql)   // insufficient_privilege
        }
    }

    @Test
    fun `audit_log triggers block update and delete even for the owner`() {
        ownerConnection().use { c ->
            exec(c, "INSERT INTO audit_log(actor_type, action, entity) VALUES ('system','view','trigger_probe')")
            assertThrows(SQLException::class.java) { exec(c, "UPDATE audit_log SET reason='x' WHERE entity='trigger_probe'") }
            assertThrows(SQLException::class.java) { exec(c, "DELETE FROM audit_log WHERE entity='trigger_probe'") }
        }
    }

    @Test
    fun `district coordinator only sees own region`() {
        withRls("district_coordinator", listOf(regionA)) { c ->
            assertEquals(1, count(c, "SELECT count(*) FROM worker WHERE id IN (${ids(c)})"))
            assertEquals(1, count(c, "SELECT count(*) FROM worker WHERE id = '$workerA'"))
            assertEquals(0, count(c, "SELECT count(*) FROM worker WHERE id = '$workerB'"))
            assertEquals(1, count(c, "SELECT count(*) FROM dependant WHERE worker_id IN (${ids(c)})"))
            assertEquals(1, count(c, "SELECT count(*) FROM capture_bundle WHERE id IN ('$bundleA','$bundleB')"))
            assertEquals(1, count(c, "SELECT count(*) FROM field_value WHERE bundle_id IN ('$bundleA','$bundleB')"))
        }
    }

    @Test
    fun `context without regions or role sees nothing and fails closed`() {
        withRls("district_coordinator", emptyList()) { c ->
            assertEquals(0, count(c, "SELECT count(*) FROM worker WHERE id IN (${ids(c)})"))
        }
        appConnection().use { c ->   // no settings at all
            assertEquals(0, count(c, "SELECT count(*) FROM worker WHERE id IN (${ids(c)})"))
        }
    }

    @Test
    fun `super admin sees all regions`() {
        withRls("super_admin") { c ->
            assertEquals(2, count(c, "SELECT count(*) FROM worker WHERE id IN (${ids(c)})"))
            assertEquals(2, count(c, "SELECT count(*) FROM dependant WHERE worker_id IN (${ids(c)})"))
            assertEquals(2, count(c, "SELECT count(*) FROM capture_bundle WHERE id IN ('$bundleA','$bundleB')"))
        }
    }

    @Test
    fun `worker role sees only own record and no capture evidence`() {
        withRls("worker", userId = workerA) { c ->
            assertEquals(1, count(c, "SELECT count(*) FROM worker WHERE id IN (${ids(c)})"))
            assertEquals(1, count(c, "SELECT count(*) FROM dependant WHERE worker_id IN (${ids(c)})"))
            assertEquals(0, count(c, "SELECT count(*) FROM capture_bundle WHERE id IN ('$bundleA','$bundleB')"))
        }
    }

    @Test
    fun `cross region write is rejected by with check`() {
        withRls("district_coordinator", listOf(regionA)) { c ->
            val ex = assertThrows(SQLException::class.java) {
                exec(c, "INSERT INTO worker(id, region_id, full_name_enc, status) VALUES ('${UUID.randomUUID()}','$regionB','\\x01','draft')")
            }
            assertEquals("42501", ex.sqlState)
        }
    }

    @Test
    fun `change_log records worker changes with monotonic cursor`() {
        withRls("super_admin") { c ->
            val w = UUID.randomUUID()
            exec(c, "INSERT INTO worker(id, region_id, full_name_enc, status) VALUES ('$w','$regionA','\\x01','draft')")
            exec(c, "UPDATE worker SET version = version + 1 WHERE id = '$w'")
            val rows = c.createStatement().use { s ->
                s.executeQuery("SELECT op, cursor FROM change_log WHERE entity_id = '$w' ORDER BY cursor").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1) to rs.getLong(2)) }
                }
            }
            assertEquals(listOf("insert", "update"), rows.map { it.first })
            assertTrue(rows[1].second > rows[0].second)
        }
    }

    @Test
    fun `job claim uses skip locked`() {
        ownerConnection().use { owner ->
            val j = UUID.randomUUID()
            exec(owner, "INSERT INTO job(id, kind, payload) VALUES ('$j','eligibility_recompute','{}')")
            withRls("system") { c1 ->
                val claimed = c1.createStatement().use { s ->
                    s.executeQuery("SELECT id FROM job WHERE id='$j' AND status='queued' AND run_after <= now() FOR UPDATE SKIP LOCKED").use { it.next() }
                }
                assertTrue(claimed)
                withRls("system") { c2 ->
                    val second = c2.createStatement().use { s ->
                        s.executeQuery("SELECT id FROM job WHERE id='$j' AND status='queued' FOR UPDATE SKIP LOCKED").use { it.next() }
                    }
                    assertFalse(second)
                }
            }
            exec(owner, "DELETE FROM job WHERE id='$j'")
        }
    }
}
