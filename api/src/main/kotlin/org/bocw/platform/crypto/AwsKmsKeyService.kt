package org.bocw.platform.crypto

import java.util.UUID

/**
 * PLACEHOLDER / NOT IMPLEMENTED. Compiles against [KeyService] so the provider can be switched with
 * `bocw.crypto.provider=aws-kms`, but every call fails until the AWS KMS SDK is added.
 *
 * Intended design: data keys generated with KMS GenerateDataKey (EncryptionContext = owner type, owner id, purpose),
 * the returned CiphertextBlob stored in data_key.wrapped_key and the CMK ARN in data_key.kms_key_id; Decrypt on unwrap;
 * destroyKeys nulls wrapped_key exactly like [LocalKeyService]; blind index key fetched from KMS/Secrets Manager.
 */
class AwsKmsKeyService(@Suppress("unused") private val kmsKeyId: String?) : KeyService {
    private fun notImplemented(): Nothing =
        throw UnsupportedOperationException("AwsKmsKeyService is not implemented: add the AWS KMS SDK and implement it (see docs/TODO-PRODUCTION.md)")

    override fun generateDataKey(owner: KeyOwner, purpose: KeyPurpose): DataKey = notImplemented()
    override fun unwrap(keyId: UUID): DataKey = notImplemented()
    override fun destroyKeys(ownerId: UUID): Int = notImplemented()
    override fun blindIndexKey(): ByteArray = notImplemented()
}
