package org.bocw.platform.capture

import java.util.UUID
import org.bocw.platform.common.Perms
import org.bocw.platform.crypto.FieldCipher
import org.bocw.platform.crypto.FieldRef
import org.bocw.platform.crypto.KeyOwner
import org.bocw.platform.crypto.KeyPurpose
import org.springframework.stereotype.Component

/**
 * Key selection for capture data. Values are encrypted under the WORKER's keys when the bundle has a worker, otherwise under
 * the BUNDLE's own key (purpose `bundle`) and re-encrypted when the worker is attached ([BundleService.attachWorker]).
 * Restricted fields always use their own purpose (`social_category` for item 2, `aadhaar` for the Aadhaar number) and are
 * only disclosed to callers holding the matching permission.
 */
@Component
class BundleCrypto(private val cipher: FieldCipher) {

    fun owner(workerId: UUID?, bundleId: UUID): KeyOwner = if (workerId != null) KeyOwner.worker(workerId) else KeyOwner.bundle(bundleId)

    fun purpose(workerId: UUID?, fieldKey: String?): KeyPurpose =
        fieldKey?.let { RESTRICTED[it]?.first } ?: if (workerId != null) KeyPurpose.WORKER_DATA else KeyPurpose.BUNDLE

    fun enc(workerId: UUID?, bundleId: UUID, table: String, column: String, rowId: UUID, value: String, fieldKey: String? = null): ByteArray =
        cipher.encryptString(owner(workerId, bundleId), purpose(workerId, fieldKey), FieldRef(table, column, rowId), value)

    fun dec(workerId: UUID?, bundleId: UUID, table: String, column: String, rowId: UUID, blob: ByteArray, fieldKey: String? = null): String =
        cipher.decryptString(owner(workerId, bundleId), purpose(workerId, fieldKey), FieldRef(table, column, rowId), blob)

    companion object {
        /** field_key -> (key purpose, permission needed to read the value). */
        val RESTRICTED: Map<String, Pair<KeyPurpose, String>> = mapOf(
            "worker.social_category" to (KeyPurpose.SOCIAL_CATEGORY to Perms.VIEW_SOCIAL_CATEGORY),
            "worker.aadhaar_no" to (KeyPurpose.AADHAAR to Perms.VIEW_AADHAAR_REF),
        )

        fun isRestricted(fieldKey: String) = fieldKey in RESTRICTED
        fun permissionFor(fieldKey: String): String? = RESTRICTED[fieldKey]?.second
    }
}
