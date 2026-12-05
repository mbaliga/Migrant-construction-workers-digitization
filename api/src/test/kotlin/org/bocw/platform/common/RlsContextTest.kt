package org.bocw.platform.common

import java.util.UUID
import org.bocw.platform.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder

@SpringBootTest
class RlsContextTest : PostgresTestBase() {
    @Autowired lateinit var rls: RlsTransactions
    @Autowired lateinit var jdbc: JdbcTemplate

    @Test
    fun `principal maps to context and worker is its own user`() {
        val id = UUID.randomUUID()
        val region = UUID.randomUUID()
        val w = RlsContext.of(AuthenticatedPrincipal(id, Role.WORKER))
        assertEquals(id, w.userId)
        val t = RlsContext.of(AuthenticatedPrincipal(id, Role.FIELD_TECH, listOf(region)))
        assertNull(t.userId)
        assertEquals(listOf(region), t.regionIds)
        assertEquals(Role.SYSTEM, RlsContext.system().role)
    }

    @Test
    fun `runAsCurrent applies the principal and fails closed without one`() {
        SecurityContextHolder.clearContext()
        assertThrows<IllegalStateException> { rls.runAsCurrent { 1 } }
        val id = UUID.randomUUID()
        val region = UUID.randomUUID()
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(AuthenticatedPrincipal(id, Role.DISTRICT_COORDINATOR, listOf(region)), null, emptyList())
        try {
            val seen = rls.runAsCurrent {
                jdbc.queryForObject("SELECT current_setting('app.role') || '|' || current_setting('app.region_ids') || '|' || current_setting('app.actor_id')", String::class.java)
            }
            assertEquals("district_coordinator|$region|$id", seen)
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    @Test
    fun `context steers row level security`() {
        val regionA = UUID.randomUUID()
        val regionB = UUID.randomUUID()
        ownerConnection().use { c ->
            c.createStatement().use { st ->
                st.execute("INSERT INTO region (id, state, district) VALUES ('$regionA', 'TS', 'RlsA'), ('$regionB', 'TS', 'RlsB')")
            }
        }
        val wA = UUID.randomUUID()
        val wB = UUID.randomUUID()
        rls.run(RlsContext.system()) {
            for ((w, r) in listOf(wA to regionA, wB to regionB))
                jdbc.update("INSERT INTO worker (id, region_id, full_name_enc, status) VALUES (?, ?, ?, 'draft')", w, r, byteArrayOf(1))
        }
        fun visible(ctx: RlsContext) = rls.run(ctx) {
            jdbc.queryForList("SELECT id FROM worker WHERE id IN (?, ?)", UUID::class.java, wA, wB).toSet()
        }
        assertEquals(setOf(wA), visible(RlsContext(Role.DISTRICT_COORDINATOR, listOf(regionA))))
        assertEquals(setOf(wA, wB), visible(RlsContext(Role.SUPER_ADMIN)))
        assertEquals(emptySet<UUID>(), visible(RlsContext(Role.DISTRICT_COORDINATOR, emptyList())))
        assertEquals(setOf(wB), visible(RlsContext(Role.WORKER, userId = wB, actorId = wB)))
    }
}
