package org.bocw.platform.audit

import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.bocw.platform.PostgresTestBase
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

open class AuditedProbe {
    @Audited(action = "view", entity = "worker_probe", idArg = 0)
    open fun readWorker(id: UUID): String = "ok"
}

@TestConfiguration
class AuditedProbeConfig {
    @Bean fun auditedProbe() = AuditedProbe()
}

@SpringBootTest
@AutoConfigureMockMvc
@Import(AuditedProbeConfig::class)
class AuditTest : PostgresTestBase() {
    @Autowired lateinit var audit: AuditService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var probe: AuditedProbe

    private fun count() = jdbc.queryForObject("SELECT count(*) FROM audit_log", Long::class.java)!!

    @Test
    fun `work that is undone leaves no rows, and work that holds leaves all of them in order`() {
        val undone = UUID.randomUUID(); val kept = UUID.randomUUID()
        runCatching { audit.whenItHolds { audit.recordAs(AuditActor.SYSTEM, "worker.create", "worker", undone); error("the second half fails") } }
        audit.whenItHolds { audit.recordAs(AuditActor.SYSTEM, "worker.create", "worker", kept); audit.recordAs(AuditActor.SYSTEM, "worker.update", "worker", kept) }
        fun of(id: UUID) = jdbc.queryForList("SELECT action FROM audit_log WHERE entity_id = ? ORDER BY id", String::class.java, id)
        assertEquals(emptyList<String>(), of(undone)); assertEquals(listOf("worker.create", "worker.update"), of(kept))
        assertTrue(audit.verifyChain().ok)
    }

    @Test
    fun `chain verifies and links rows`() {
        repeat(5) { audit.recordAs(AuditActor.SYSTEM, "view", "worker", UUID.randomUUID(), "support ticket", mapOf("fields" to "name,phone", "a" to "b")) }
        val r = audit.verifyChain()
        assertTrue(r.ok, r.reason)
        assertTrue(r.rowsChecked >= 5)
        val rows = jdbc.queryForList("SELECT prev_hash, row_hash FROM audit_log ORDER BY id DESC LIMIT 2")
        assertTrue((rows[1]["row_hash"] as ByteArray).contentEquals(rows[0]["prev_hash"] as ByteArray))
    }

    @Test
    fun `record autofills actor request id and ip from context`() {
        val actor = UUID.randomUUID()
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(
            AuthenticatedPrincipal(actor, Role.STATE_ADMIN), null, emptyList(),
        )
        try {
            org.slf4j.MDC.put("request_id", "req-audit-0001")
            audit.record("export", "worker", null, "monthly export")
        } finally {
            org.slf4j.MDC.remove("request_id")
            SecurityContextHolder.clearContext()
        }
        val row = jdbc.queryForMap("SELECT actor_type, actor_id, actor_role, action, request_id, reason FROM audit_log WHERE request_id = 'req-audit-0001'")
        assertEquals("admin", row["actor_type"])
        assertEquals(actor.toString(), row["actor_id"].toString())
        assertEquals("state_admin", row["actor_role"])
        assertEquals("export", row["action"])
        assertTrue(audit.verifyChain().ok)
    }

    @Test
    fun `tampering with a row is detected (and with the chain link)`() {
        audit.recordAs(AuditActor.SYSTEM, "view", "worker", UUID.randomUUID(), "tamper-target")
        audit.recordAs(AuditActor.SYSTEM, "view", "worker", UUID.randomUUID(), "after-target")
        assertTrue(audit.verifyChain().ok)
        val id = jdbc.queryForObject("SELECT id FROM audit_log WHERE reason = 'tamper-target' ORDER BY id DESC LIMIT 1", Long::class.java)!!
        // A superuser can only get past the immutability triggers with replication-role tricks; the hash chain still catches it.
        ownerConnection().use { c ->
            c.createStatement().use { st ->
                st.execute("SET session_replication_role = replica")
                st.execute("UPDATE audit_log SET reason = 'edited' WHERE id = $id")
            }
        }
        try {
            val r = audit.verifyChain()
            assertFalse(r.ok)
            assertEquals(id, r.firstBrokenId)
        } finally {
            ownerConnection().use { c ->
                c.createStatement().use { st ->
                    st.execute("SET session_replication_role = replica")
                    st.execute("UPDATE audit_log SET reason = 'tamper-target' WHERE id = $id")
                }
            }
        }
        assertTrue(audit.verifyChain().ok)
    }

    @Test
    fun `deleting a row from the middle breaks the chain`() {
        audit.recordAs(AuditActor.SYSTEM, "view", "worker", null, "del-1")
        audit.recordAs(AuditActor.SYSTEM, "view", "worker", null, "del-2")
        audit.recordAs(AuditActor.SYSTEM, "view", "worker", null, "del-3")
        val rowJson = jdbc.queryForObject("SELECT to_jsonb(a)::text FROM audit_log a WHERE reason = 'del-2'", String::class.java)!!
        ownerConnection().use { c ->
            c.createStatement().use { st ->
                st.execute("SET session_replication_role = replica")
                st.execute("DELETE FROM audit_log WHERE reason = 'del-2'")
            }
        }
        try {
            val r = audit.verifyChain()
            assertFalse(r.ok)
            assertNotNull(r.firstBrokenId)
        } finally {
            ownerConnection().use { c ->
                c.prepareStatement("INSERT INTO audit_log OVERRIDING SYSTEM VALUE SELECT * FROM jsonb_populate_record(NULL::audit_log, ?::jsonb)").use { ps ->
                    ps.setString(1, rowJson); ps.executeUpdate()
                }
            }
        }
        assertTrue(audit.verifyChain().ok)
    }

    @Test
    fun `concurrent appends keep the chain valid`() {
        val before = count()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (1..8).map { t ->
                Callable { repeat(25) { i -> audit.recordAs(AuditActor.SYSTEM, "view", "worker", UUID.randomUUID(), "t$t-$i") } }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        assertEquals(before + 200, count())
        val r = audit.verifyChain()
        assertTrue(r.ok, r.reason)
    }

    @Test
    fun `bocw_app cannot update delete or truncate the log`() {
        audit.recordAs(AuditActor.SYSTEM, "view", "worker", null, "immutable")
        appConnection().use { c ->
            for (sql in listOf("UPDATE audit_log SET reason = 'x'", "DELETE FROM audit_log", "TRUNCATE audit_log")) {
                val e = assertThrows<SQLException>(sql) { c.createStatement().use { it.execute(sql) } }
                assertEquals("42501", e.sqlState, sql)   // insufficient_privilege
            }
            assertTrue(c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM audit_log").use { it.next(); it.getLong(1) } } > 0)
        }
        // even the owner is stopped by the trigger without replication-role tricks
        ownerConnection().use { c -> assertThrows<SQLException> { c.createStatement().use { it.execute("UPDATE audit_log SET reason = 'x'") } } }
    }

    @Test
    fun `audited annotation records the access with the entity id`() {
        val id = UUID.randomUUID()
        assertEquals("ok", probe.readWorker(id))
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity = 'worker_probe' AND entity_id = ? AND action = 'view'", Int::class.java, id))
    }

    @Test
    fun `verify endpoint is super_admin only`() {
        fun auth(role: Role) = authentication(UsernamePasswordAuthenticationToken(AuthenticatedPrincipal(UUID.randomUUID(), role), null, emptyList()))
        mvc.perform(get("/v1/admin/audit/verify").with(auth(Role.SUPER_ADMIN)))
            .andExpect(status().isOk).andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.rowsChecked").isNumber)
        mvc.perform(get("/v1/admin/audit/verify").with(auth(Role.STATE_ADMIN))).andExpect(status().isForbidden)
        mvc.perform(get("/v1/admin/audit/verify")).andExpect(status().isUnauthorized)
        assertTrue(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'audit_verify'", Int::class.java)!! >= 1)
    }

    @Test
    fun `canonical detail ignores key order and ip normalisation is literal only`() {
        assertEquals(AuditService.canonicalDetail(mapOf("b" to "1", "a" to "2")), AuditService.canonicalDetail(mapOf("a" to "2", "b" to "1")))
        assertEquals("127.0.0.1", AuditService.normaliseIp("127.0.0.1"))
        assertNull(AuditService.normaliseIp("evil.example.com"))
    }
}
