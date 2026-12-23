package org.bocw.platform.identity

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import java.security.MessageDigest
import java.time.Clock
import java.util.UUID
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Role
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.UnauthorizedException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Claims we need from a verified external (OIDC) id_token. [email] is only used to link a first login to an admin_user row, and only
 * when the IdP says it is verified ([emailVerified]).
 */
data class OidcIdentity(
    val subject: String,
    val email: String?,
    val emailVerified: Boolean = false,
    /** `iss` + `jti` of the token when it has a jti; null = the whole token is the replay key. */
    val replayKey: String? = null,
    /** Until when the token could be accepted (exp + skew); null = one hour from now. */
    val expiresAt: java.time.Instant? = null,
)

/** Verifies an id_token from the NGO's identity provider (Keycloak/Entra/Google Workspace...). */
interface OidcTokenVerifier {
    /**
     * [nonce]: the nonce the app put in the authorization request (Authorization Code + PKCE on the phone); it must come back in the token.
     * @throws InvalidTokenException when the token is not valid (signature, issuer, audience, expiry, nonce).
     */
    fun verify(idToken: String, nonce: String? = null): OidcIdentity
}

/** Default when `bocw.identity.oidc.issuer` is not configured: every OIDC login answers 501 `oidc_not_configured`. */
class StubOidcTokenVerifier : OidcTokenVerifier {
    override fun verify(idToken: String, nonce: String?): OidcIdentity = throw OidcNotConfiguredException()
}

class OidcNotConfiguredException : ApiException(HttpStatus.NOT_IMPLEMENTED, "oidc_not_configured", "External identity provider is not configured")

@Configuration
class OidcConfig {
    /** The real verifier (issuer JWKS, cached) when an issuer is configured; the stub otherwise. */
    @Bean
    @ConditionalOnMissingBean(OidcTokenVerifier::class)
    fun oidcTokenVerifier(props: AppProperties, clock: Clock): OidcTokenVerifier {
        val cfg = props.identity.oidc
        return if (cfg.issuer.isBlank()) StubOidcTokenVerifier() else NimbusOidcTokenVerifier.fromConfig(cfg, clock)
    }
}

/**
 * Replay protection for OIDC sign-in: server-issued single-use nonces bound to the client that asked for them (only hashes are stored),
 * and a register of exchanged id_tokens (by `iss`+`jti`, or the token hash) kept until the token expires. Expired rows are purged nightly.
 */
@Component
class OidcReplayGuard(private val jdbc: JdbcTemplate, private val rls: RlsTransactions, private val clock: Clock) {
    private val random = java.security.SecureRandom()

    fun start(): OidcStartResponse {
        val now = clock.instant()
        val nonce = randomToken()
        val binding = randomToken()
        rls.run(RlsContext.system()) {
            val pending = jdbc.queryForObject("SELECT count(*) FROM oidc_login_nonce WHERE expires_at > ?", Int::class.java, ts(now))!!
            if (pending >= MAX_PENDING) throw org.bocw.platform.common.TooManyRequestsException("Too many sign-ins in progress", retryAfterSeconds = 60)
            jdbc.update(
                "INSERT INTO oidc_login_nonce (nonce_hash, binding_hash, expires_at) VALUES (?, ?, ?)",
                sha256(nonce), sha256(binding), ts(now.plus(NONCE_TTL)),
            )
        }
        return OidcStartResponse(nonce, binding, NONCE_TTL.seconds)
    }

    /** Atomically consumes the nonce: true once, for the right binding, before expiry. */
    fun consumeNonce(nonce: String, binding: String): Boolean = rls.run(RlsContext.system()) {
        jdbc.query(
            "DELETE FROM oidc_login_nonce WHERE nonce_hash = ? AND binding_hash = ? AND expires_at > ? RETURNING 1",
            { rs, _ -> rs.getInt(1) }, sha256(nonce), sha256(binding), ts(clock.instant()),
        ).isNotEmpty()
    }

    /** Records the token; false when it was exchanged before. */
    fun firstUse(idToken: String, identity: OidcIdentity): Boolean {
        val now = clock.instant()
        val until = identity.expiresAt?.takeIf { it.isAfter(now) } ?: now.plus(java.time.Duration.ofHours(1))
        return rls.run(RlsContext.system()) {
            jdbc.update(
                "INSERT INTO oidc_token_seen (token_hash, expires_at) VALUES (?, ?) ON CONFLICT (token_hash) DO NOTHING",
                sha256(identity.replayKey ?: "token\n$idToken"), ts(until),
            ) == 1
        }
    }

    private fun randomToken(): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
    private fun sha256(s: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())

    companion object {
        val NONCE_TTL: java.time.Duration = java.time.Duration.ofMinutes(10)
        const val MAX_PENDING = 10_000
    }
}

/** Issues our JWT for back-office users; the role, regions and permissions always come from admin_user. */
@Component
class AdminAuthService(
    private val jdbc: JdbcTemplate,
    private val rls: RlsTransactions,
    private val subjects: SubjectLookup,
    private val tokens: TokenService,
    private val audit: AuditService,
    private val clock: Clock,
) {
    // admin_user is behind RLS: login lookups run under the system context
    fun loginByOidc(identity: OidcIdentity): AuthTokens {
        // an unverified email never links an IdP account to an admin (anyone can put any address on a self-service IdP account)
        val linkEmail = identity.email?.takeIf { identity.emailVerified }
        val id = rls.run(RlsContext.system()) { jdbc.query(
            """SELECT id FROM admin_user WHERE status = 'active' AND deleted_at IS NULL
               AND (oidc_subject = ? OR (oidc_subject IS NULL AND ?::text IS NOT NULL AND lower(email) = lower(?)))
               ORDER BY (oidc_subject IS NOT NULL) DESC LIMIT 1""",
            { rs, _ -> rs.getObject(1, UUID::class.java) }, identity.subject, linkEmail, linkEmail,
        ).firstOrNull()?.also { id ->
            if (linkEmail != null) jdbc.update("UPDATE admin_user SET oidc_subject = ? WHERE id = ? AND oidc_subject IS NULL", identity.subject, id)
        } } ?: throw UnauthorizedException("Invalid credentials", "invalid_credentials")
        return issue(id, "oidc")
    }

    fun issue(adminId: UUID, method: String): AuthTokens {
        val p = subjects.load("admin", adminId, null) ?: throw UnauthorizedException("Invalid credentials", "invalid_credentials")
        rls.run(RlsContext.system()) { jdbc.update("UPDATE admin_user SET last_login_at = ? WHERE id = ?", ts(clock.instant()), adminId) }
        audit.recordAs(AuditActor.of(p), "login", "admin_user", adminId, detail = mapOf("method" to method))
        return tokens.issueNewSession(p)
    }
}

/**
 * TEST SERVERS ONLY: password login against admins declared in configuration (profiles `dev` and `beta`; ProdSecretsGuard refuses it under `prod`). The bean does not exist unless
 * `bocw.identity.dev-admin-login.enabled=true`, so the endpoint answers 404 everywhere else.
 */
@Component
@ConditionalOnProperty("bocw.identity.dev-admin-login.enabled", havingValue = "true")
class DevAdminLoginService(private val jdbc: JdbcTemplate, private val rls: RlsTransactions, private val admin: AdminAuthService, props: AppProperties) {
    private val configured = props.identity.devAdminLogin.admins
    private val log = LoggerFactory.getLogger(javaClass)

    init {
        log.warn("DEV admin password login is ENABLED with {} demo admins. Never enable this in production.", configured.size)
    }

    fun login(username: String, password: String): AuthTokens {
        val entry = configured.firstOrNull { it.email.equals(username.trim(), ignoreCase = true) }
        // compare against a dummy when unknown so timing does not reveal which usernames exist
        val expected = (entry?.password ?: "dummy-password-for-timing").toByteArray()
        val ok = MessageDigest.isEqual(sha256(expected), sha256(password.toByteArray())) && entry != null
        if (!ok) throw UnauthorizedException("Invalid credentials", "invalid_credentials")
        val id = rls.run(RlsContext.system()) {
            jdbc.query("SELECT id FROM admin_user WHERE lower(email) = lower(?) AND deleted_at IS NULL", { rs, _ -> rs.getObject(1, UUID::class.java) }, entry!!.email).firstOrNull()
        }
            ?: throw UnauthorizedException("Invalid credentials", "invalid_credentials")
        return admin.issue(id, "dev_password")
    }
}

/** Creates the demo regions and admins from configuration (dev profile only; idempotent). */
@Component
@ConditionalOnProperty("bocw.identity.dev-admin-login.enabled", havingValue = "true")
class DevAdminSeeder(private val jdbc: JdbcTemplate, private val rls: RlsTransactions, private val access: AccessAdminService, props: AppProperties) : ApplicationRunner {
    private val cfg = props.identity.devAdminLogin
    private val admins = cfg.admins

    override fun run(args: ApplicationArguments?) {
        rls.run(RlsContext.system()) { seed() }
        // sample staff numbers, for the sign-in everybody uses
        for (a in admins.filter { it.phone.isNotEmpty() }) {
            rls.run(RlsContext.system()) {
                jdbc.query("SELECT id FROM admin_user WHERE lower(email) = lower(?) AND deleted_at IS NULL", { rs, _ -> rs.getObject(1, UUID::class.java) }, a.email).firstOrNull()
            }?.let { access.samplePhone("office", it, a.phone, cfg.staffPin) }
        }
        if (cfg.techPhone.isNotEmpty()) rls.run(RlsContext.system()) {
            jdbc.query(
                """SELECT t.id FROM field_tech t LEFT JOIN region r ON r.id = t.assigned_region_id WHERE t.status = 'active' AND t.deleted_at IS NULL AND t.employee_code LIKE 'TS-FT-%'
                    ORDER BY (r.district = 'Hyderabad') DESC NULLS LAST, t.employee_code LIMIT 1""",
            ) { rs, _ -> rs.getObject(1, UUID::class.java) }.firstOrNull()
        }?.let { access.samplePhone("field", it, cfg.techPhone, cfg.staffPin) }
    }

    private fun seed() {
        val state = demoId("state:Telangana")
        jdbc.update("INSERT INTO region (id, state, district) VALUES (?, 'Telangana', NULL) ON CONFLICT (id) DO NOTHING", state)
        for (a in admins) {
            val districtIds = a.districts.map { d ->
                demoId("district:$d").also {
                    jdbc.update("INSERT INTO region (id, state, district, parent_id) VALUES (?, 'Telangana', ?, ?) ON CONFLICT (id) DO NOTHING", it, d, state)
                }
            }
            val role = Role.fromWire(a.role)
            val regionIds = when (role) {
                Role.SUPER_ADMIN -> emptyList()
                Role.STATE_ADMIN -> listOf(state)
                else -> districtIds
            }
            val exists = jdbc.queryForObject("SELECT count(*) FROM admin_user WHERE lower(email) = lower(?) AND deleted_at IS NULL", Int::class.java, a.email)!!
            if (exists == 0) {
                jdbc.update(
                    "INSERT INTO admin_user (id, email, display_name, role, region_ids) VALUES (?, ?, ?, ?, ?)",
                    demoId("admin:${a.email}"), a.email, "Demo ${a.role}", a.role, regionIds.toTypedArray(),
                )
            }
        }
    }

    companion object {
        fun demoId(key: String): UUID = UUID.nameUUIDFromBytes("bocw-demo/$key".toByteArray())
    }
}

@RestController
@RequestMapping("/v1/auth/admin")
@Tag(name = "Auth: admin", description = "Back-office login. Production uses the external OIDC provider; the password login exists in the dev profile only.")
class AdminAuthController(
    private val devLogin: ObjectProvider<DevAdminLoginService>,
    private val oidc: OidcTokenVerifier,
    private val admin: AdminAuthService,
    private val replay: OidcReplayGuard,
    private val props: AppProperties,
) {
    @PostMapping("/login")
    @Operation(summary = "DEV ONLY: username/password admin login", description = "404 unless the `dev` profile enabled `bocw.identity.dev-admin-login`.")
    fun login(@Valid @RequestBody body: AdminLoginBody): AuthTokens =
        (devLogin.ifAvailable ?: throw NotFoundException()).login(body.username, body.password)

    @PostMapping("/oidc/start")
    @Operation(
        summary = "Start an OIDC sign-in: a server-issued, single-use nonce",
        description = "Returns a random `nonce` (put it in the authorization request) and a `login_binding` (keep it on the phone, never send it to the IdP). " +
            "Both must come back to `/oidc` within `expires_in` seconds; the pair is consumed on first use. 501 `oidc_not_configured` while no issuer is configured; " +
            "429 `too_many_requests` when too many sign-ins are pending.",
    )
    fun oidcStart(): OidcStartResponse {
        if (oidc is StubOidcTokenVerifier) throw OidcNotConfiguredException()
        return replay.start()
    }

    @PostMapping("/oidc")
    @Operation(
        summary = "Exchange an external OIDC id_token for our JWT",
        description = "For admins signing in on the phone with Authorization Code + PKCE (AppAuth): call `/oidc/start` first, put its `nonce` in the authorization " +
            "request, then send the IdP's `id_token` with that `nonce` and the `login_binding`. The token is checked against the configured issuer's JWKS (signature, " +
            "`iss`, `aud`, `azp`, `exp`/`iat`/`nbf` with 60 s skew, `nonce`); the server-issued nonce is consumed (single use, 10 min) and the token itself is " +
            "recorded until it expires, so an id_token is accepted once only. 501 `oidc_not_configured` while no issuer is configured; 401 `invalid_credentials` for " +
            "any invalid, replayed or unbound token. Role, regions and permissions come from admin_user only (never from IdP claims): the user must exist there, " +
            "matched by `oidc_subject`, or on first login by a VERIFIED email (then the subject is stored).",
    )
    fun oidcLogin(@Valid @RequestBody body: OidcLoginBody): AuthTokens {
        val nonce = body.nonce?.takeIf { it.isNotBlank() }
        val binding = body.loginBinding?.takeIf { it.isNotBlank() }
        val identity = try {
            oidc.verify(body.idToken, nonce)
        } catch (e: InvalidTokenException) {
            throw UnauthorizedException("Invalid credentials", "invalid_credentials")
        }
        // the nonce must be one this server issued, to this client (binding), unused and unexpired; consumed whatever happens next
        if (props.identity.oidc.requireNonce || nonce != null || binding != null) {
            if (nonce == null || binding == null || !replay.consumeNonce(nonce, binding)) throw UnauthorizedException("Invalid credentials", "invalid_credentials")
        }
        if (!replay.firstUse(body.idToken, identity)) throw UnauthorizedException("Invalid credentials", "invalid_credentials")
        return admin.loginByOidc(identity)
    }
}
