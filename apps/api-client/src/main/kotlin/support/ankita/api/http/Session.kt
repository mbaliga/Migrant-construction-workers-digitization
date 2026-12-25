package support.ankita.api.http

import kotlinx.serialization.Serializable

/** Tokens of the signed-in user. Persisted by the app in its encrypted store; never logged. */
@Serializable
data class Session(
    val accessToken: String,
    /** Null for emulation (view-as-tech) tokens: they cannot be refreshed and simply expire. */
    val refreshToken: String?,
    val role: String,
    val accessExpiresAtMs: Long,
    val subject: String? = null,
)

interface TokenStore {
    fun current(): Session?
    fun save(session: Session?)
}

class InMemoryTokenStore(initial: Session? = null) : TokenStore {
    @Volatile private var session: Session? = initial
    override fun current(): Session? = session
    override fun save(session: Session?) { this.session = session }
}

/** Whose token it is, read on the phone. For keeping things apart on this phone only: the server checks the token itself. */
fun subjectOf(accessToken: String): String? = runCatching {
    val claims = String(java.util.Base64.getUrlDecoder().decode(accessToken.split('.')[1]), Charsets.UTF_8)
    (kotlinx.serialization.json.Json.parseToJsonElement(claims) as kotlinx.serialization.json.JsonObject)["sub"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content }
}.getOrNull()
