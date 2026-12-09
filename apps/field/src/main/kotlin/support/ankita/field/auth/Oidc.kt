package support.ankita.field.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.suspendCancellableCoroutine
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class OidcException(message: String) : Exception(message)

/**
 * Admin sign-in on the phone: OpenID Connect Authorization Code + PKCE via AppAuth (system browser / Custom Tab,
 * never a WebView). The nonce comes from the server (`POST /v1/auth/admin/oidc/start`, single use); the id_token is exchanged
 * at `POST /v1/auth/admin/oidc` with that nonce and its binding. Issuer and client id are build
 * settings (`-PoidcIssuer=... -PoidcClientId=...`); with no issuer the button explains it is not set up.
 */
class Oidc(context: Context, private val issuer: String, private val clientId: String, private val redirectUri: String) {
    private val service = AuthorizationService(context)

    val configured: Boolean get() = issuer.isNotBlank()

    /** [nonce]: the server-issued nonce from `POST /v1/auth/admin/oidc/start`; the IdP puts it in the id_token. */
    suspend fun authorizationIntent(nonce: String): Intent {
        val config = suspendCancellableCoroutine<AuthorizationServiceConfiguration> { cont ->
            AuthorizationServiceConfiguration.fetchFromIssuer(Uri.parse(issuer)) { cfg, ex ->
                when {
                    cfg != null -> cont.resume(cfg)
                    else -> cont.resumeWithException(OidcException("discovery failed: ${ex?.type ?: -1}/${ex?.code ?: -1}"))
                }
            }
        }
        val request = AuthorizationRequest.Builder(config, clientId, ResponseTypeValues.CODE, Uri.parse(redirectUri))
            .setScope("openid profile email")
            .setNonce(nonce)
            .build() // AppAuth adds PKCE (S256) and state by default
        return service.getAuthorizationRequestIntent(request)
    }

    /** Handles the browser result and returns the id_token. */
    suspend fun idTokenFrom(result: Intent?): String {
        val data = result ?: throw OidcException("cancelled")
        val response = AuthorizationResponse.fromIntent(data)
        val error = AuthorizationException.fromIntent(data)
        if (response == null) throw OidcException("authorization failed: ${error?.type ?: -1}/${error?.code ?: -1}")
        return suspendCancellableCoroutine { cont ->
            service.performTokenRequest(response.createTokenExchangeRequest()) { token, ex ->
                val id = token?.idToken
                if (id != null) cont.resume(id) else cont.resumeWithException(OidcException("token exchange failed: ${ex?.type ?: -1}/${ex?.code ?: -1}"))
            }
        }
    }

    fun dispose() = service.dispose()
}
