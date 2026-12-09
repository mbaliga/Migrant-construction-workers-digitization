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
