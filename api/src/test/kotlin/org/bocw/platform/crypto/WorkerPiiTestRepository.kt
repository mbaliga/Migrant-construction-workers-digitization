package org.bocw.platform.crypto

import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

/**
 * Reference pattern for later modules (worker/dependant/nominee repositories): hand-written SQL, every `_enc` value goes
 * through [EncryptedColumns] with (table, column, row id) bound as AAD, every `_bidx` value through [BlindIndex].
 * Test-only; the production worker repository lives in the enrollment module.
 */
class WorkerPiiTestRepository(private val jdbc: JdbcTemplate, private val columns: EncryptedColumns) {
    data class Row(val fullName: String, val phone: String?, val aadhaarRef: String?, val socialCategory: String?)

    fun insert(id: UUID, regionId: UUID, fullName: String, phone: String?, aadhaarRef: String?, socialCategory: String?) {
        val rc = columns.forRow("worker", id, workerId = id)
        jdbc.update(
            """INSERT INTO worker (id, region_id, full_name_enc, name_bidx, phone_enc, phone_bidx, aadhaar_ref_enc, social_category_enc, status)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'draft')""",
            id, regionId, rc.enc("full_name_enc", fullName), columns.blind.name(fullName),
            rc.enc("phone_enc", phone), columns.blind.phone(phone), rc.enc("aadhaar_ref_enc", aadhaarRef), rc.enc("social_category_enc", socialCategory),
        )
    }

    fun read(id: UUID): Row? {
        val rc = columns.forRow("worker", id, workerId = id)
        return jdbc.query(
            "SELECT full_name_enc, phone_enc, aadhaar_ref_enc, social_category_enc FROM worker WHERE id = ?",
            { rs, _ ->
                Row(
                    rc.dec("full_name_enc", rs.getBytes(1))!!, rc.dec("phone_enc", rs.getBytes(2)),
                    rc.dec("aadhaar_ref_enc", rs.getBytes(3)), rc.dec("social_category_enc", rs.getBytes(4)),
                )
            },
            id,
        ).firstOrNull()
    }

    fun findIdByPhone(rawPhone: String): UUID? =
        jdbc.query("SELECT id FROM worker WHERE phone_bidx = ?", { rs, _ -> UUID.fromString(rs.getString(1)) }, columns.blind.phone(rawPhone)).firstOrNull()
}
