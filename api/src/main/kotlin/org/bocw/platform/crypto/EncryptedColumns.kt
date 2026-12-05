package org.bocw.platform.crypto

import java.util.UUID
import org.springframework.stereotype.Component

/**
 * The component later modules use for worker/dependant/nominee persistence. Picks the key purpose from the column name
 * (`aadhaar_ref_enc` -> aadhaar, `social_category_enc` -> social_category, everything else -> worker_data) and always
 * encrypts under the WORKER's key, so erasing a worker shreds the dependants and nominees too.
 *
 *     val rc = encryptedColumns.forRow(table = "worker", rowId = workerId, workerId = workerId)
 *     jdbc.update("INSERT ... full_name_enc, name_bidx ...", rc.enc("full_name_enc", name), blind.name(name))
 *     val name = rc.dec("full_name_enc", bytesFromDb)
 */
@Component
class EncryptedColumns(val cipher: FieldCipher, val blind: BlindIndex) {

    fun forRow(table: String, rowId: UUID, workerId: UUID): RowCrypto = RowCrypto(cipher, table, rowId, KeyOwner.worker(workerId))

    class RowCrypto internal constructor(
        private val cipher: FieldCipher,
        private val table: String,
        private val rowId: UUID,
        private val owner: KeyOwner,
    ) {
        private fun ref(column: String) = FieldRef(table, column, rowId)

        fun enc(column: String, value: String?): ByteArray? =
            value?.let { cipher.encryptString(owner, purposeFor(column), ref(column), it) }

        fun dec(column: String, blob: ByteArray?): String? =
            blob?.let { cipher.decryptString(owner, purposeFor(column), ref(column), it) }

        fun encBytes(column: String, value: ByteArray?): ByteArray? =
            value?.let { cipher.encrypt(owner, purposeFor(column), ref(column), it) }

        fun decBytes(column: String, blob: ByteArray?): ByteArray? =
            blob?.let { cipher.decrypt(owner, purposeFor(column), ref(column), it) }
    }

    companion object {
        fun purposeFor(column: String): KeyPurpose = when (column) {
            "aadhaar_ref_enc" -> KeyPurpose.AADHAAR
            "social_category_enc" -> KeyPurpose.SOCIAL_CATEGORY
            else -> KeyPurpose.WORKER_DATA
        }
    }
}
