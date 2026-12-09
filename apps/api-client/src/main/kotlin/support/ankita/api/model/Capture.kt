package support.ankita.api.model

import kotlinx.serialization.Serializable

@Serializable
data class UploadTarget(
    val kind: String,
    val id: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val expiresAt: String? = null,
)

/** `POST /v1/bundles` answer (201 new, 200 repeat with fresh URLs for files still missing). */
@Serializable
data class BundleCreated(
    val id: String,
    val status: String,
    val uploads: List<UploadTarget> = emptyList(),
)
