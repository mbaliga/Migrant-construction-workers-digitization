package support.ankita.api.http

import kotlinx.serialization.encodeToString
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import support.ankita.api.ApiJson
import support.ankita.api.model.AuthTokens
import support.ankita.api.model.RefreshBody

/** Adds `Accept-Language` (en, te or hi, the worker's pick) and the bearer token to every request. */
internal class HeadersInterceptor(
    private val tokens: TokenStore,
    private val language: () -> String,
    private val userAgent: String,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val b = chain.request().newBuilder()
            .header("Accept-Language", language())
            .header("User-Agent", userAgent)
        if (chain.request().header(NO_AUTH) != null) {
            b.removeHeader(NO_AUTH)
        } else {
            tokens.current()?.let { b.header("Authorization", "Bearer ${it.accessToken}") }
        }
        return chain.proceed(b.build())
    }

    companion object {
        /** Marker header for login endpoints: no Authorization is attached. Removed before sending. */
        const val NO_AUTH = "X-Ankita-No-Auth"
    }
}

/**
 * On 401, refreshes once with the rotating refresh token and retries. Single-flight: concurrent 401s wait for one
 * refresh and reuse its result. A refused refresh clears the session and calls [onSessionExpired].
 */
internal class TokenRefreshAuthenticator(
    private val tokens: TokenStore,
    private val baseUrl: String,
    private val refreshClient: () -> OkHttpClient,
    private val nowMs: () -> Long,
    private val onSessionExpired: () -> Unit,
) : Authenticator {
    private val lock = Any()

    override fun authenticate(route: Route?, response: Response): Request? {
        if (response.request.header("Authorization") == null) return null // login call: nothing to refresh
        if (priorCount(response) >= 2) return null
        val sentToken = response.request.header("Authorization")?.removePrefix("Bearer ")
        synchronized(lock) {
            val current = tokens.current() ?: return null
            if (current.accessToken != sentToken) {
                // Another thread refreshed while this request was in flight.
                return response.request.newBuilder().header("Authorization", "Bearer ${current.accessToken}").build()
            }
            val refresh = current.refreshToken
            if (refresh == null) {
                expire()
                return null
            }
            // offline, or the server has a fault: that IOException goes to the caller like any lost connection, and the session stays for a later try
            val fresh = doRefresh(refresh) ?: run {
                expire()
                return null
            }
            tokens.save(fresh)
            return response.request.newBuilder().header("Authorization", "Bearer ${fresh.accessToken}").build()
        }
    }

    private fun expire() {
        tokens.save(null)
        onSessionExpired()
    }

    private fun doRefresh(refreshToken: String): Session? {
        val body = ApiJson.encodeToString(RefreshBody(refreshToken)).toRequestBody(JSON)
        val req = Request.Builder().url(baseUrl.trimEnd('/') + "/v1/auth/refresh").post(body).build()
        refreshClient().newCall(req).execute().use { r ->
            if (r.code == 401 || r.code == 403) return null        // only a real no ends the session
            if (!r.isSuccessful) throw java.io.IOException("refresh answered ${r.code}")
            val t = ApiJson.decodeFromString(AuthTokens.serializer(), r.body!!.string())
            return t.toSession(nowMs())
        }
    }

    private fun priorCount(response: Response): Int {
        var n = 1
        var r = response.priorResponse
        while (r != null) { n++; r = r.priorResponse }
        return n
    }

    companion object {
        private val JSON = "application/json".toMediaType()
    }
}

fun AuthTokens.toSession(nowMs: Long): Session =
    Session(accessToken, refreshToken, role, nowMs + expiresIn * 1000, subject)
