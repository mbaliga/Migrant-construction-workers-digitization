package org.bocw.platform.identity

import java.net.Inet6Address
import java.net.InetAddress
import java.time.Clock
import java.time.Duration
import org.bocw.platform.audit.AuditActor
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.TooManyRequestsException
import org.bocw.platform.common.UnauthorizedException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

/**
 * Limits failed sign-ins for each internet address, on top of the limits for each worker and each code. When there are far more failures than usual in
 * the whole service, every address gets fewer tries for as long as that lasts. Nobody is refused for what others did: a stranger cannot shut the door for all.
 * A try is counted BEFORE it is checked and forgotten again when it was right, so many tries at the same moment cannot slip past the limit.
 * Only failures count: a camp where everybody shares one address and types correctly never meets it. A paused PIN leaves the way in by SMS code open.
 */
@Service
class SignInGuard(
    private val jdbc: JdbcTemplate,
    private val clock: Clock,
    private val audit: AuditService,
    props: AppProperties,
) {
    enum class Kind(val wire: String) { PIN("pin"), CODE("code") }

    private class Limits(val hour: Int, val day: Int, val allHour: Int)

    /** Tries left for each address in an hour while the whole service sees too many failures. */
    private fun strained(hour: Int) = maxOf(hour / 6, 5)

    private val limits = props.identity.let {
        mapOf(
            Kind.PIN to Limits(it.pinFailuresPerIpPerHour, it.pinFailuresPerIpPerDay, it.pinFailuresPerHour),
            Kind.CODE to Limits(it.otpFailuresPerIpPerHour, it.otpFailuresPerIpPerDay, it.otpFailuresPerHour),
        )
    }

    /** Runs [check]; a 401 from it counts as a failure of [ip]. Throws 429 `sign_in_paused` when the address failed too often. */
    fun <T> watch(kind: Kind, ip: String?, check: () -> T): T {
        val address = address(ip)
        val now = clock.instant()
        val limit = limits.getValue(kind)
        val id = jdbc.queryForObject("INSERT INTO signin_try (kind, address, at) VALUES (?, ?, ?) RETURNING id", Long::class.java, kind.wire, address, ts(now))!!
        val hour = ts(now.minus(HOUR)); val day = ts(now.minus(DAY))
        val (mineHour, mineDay, allHour) = jdbc.queryForObject(
            """SELECT (SELECT count(*) FROM signin_try WHERE kind = ? AND address = ? AND at > ?), (SELECT count(*) FROM signin_try WHERE kind = ? AND address = ? AND at > ?),
                      (SELECT count(*) FROM signin_try WHERE kind = ? AND at > ?)""",
            { rs, _ -> Triple(rs.getInt(1), rs.getInt(2), rs.getInt(3)) }, kind.wire, address, hour, kind.wire, address, day, kind.wire, hour,
        )!!
        val strain = allHour > limit.allHour
        if (strain) note(kind, "all", now)                // for the people who watch the server
        if (mineHour > (if (strain) strained(limit.hour) else limit.hour) || mineDay > limit.day) {
            forget(id)                                    // a refused try adds nothing, so waiting always helps
            note(kind, "address", now)
            throw TooManyRequestsException("Too many failed sign-ins from here", "sign_in_paused", HOUR.seconds)
        }
        val result = try {
            check()
        } catch (e: UnauthorizedException) {
            throw e
        } catch (e: Exception) {
            forget(id)
            throw e
        }
        forget(id)
        return result
    }

    private val noted = java.util.concurrent.ConcurrentHashMap<String, java.time.Instant>()

    /** For the audit log: that it happened, without the address, and at most once a minute so that nobody can flood the log. */
    private fun note(kind: Kind, scope: String, now: java.time.Instant) {
        val key = kind.wire + scope
        val before = noted[key]
        if (before != null && before.isAfter(now.minusSeconds(60))) return
        noted[key] = now
        audit.recordAs(AuditActor.SYSTEM, "sign_in.paused", "identity", null, detail = mapOf("kind" to kind.wire, "scope" to scope))
    }

    private fun forget(id: Long) { jdbc.update("DELETE FROM signin_try WHERE id = ?", id) }

    companion object {
        private val HOUR: Duration = Duration.ofHours(1)
        private val DAY: Duration = Duration.ofDays(1)

        /** One household or phone usually holds a whole IPv6 /64, so its addresses count as one. [ip] is a literal address, never a name to look up. */
        fun address(ip: String?): String {
            if (ip.isNullOrBlank() || !ip.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '.' || it == ':' }) return "unknown"
            val a = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return "unknown"
            if (a !is Inet6Address) return a.hostAddress
            return a.address.take(8).chunked(2).joinToString(":") { (hi, lo) -> "%x".format((hi.toInt() and 0xff shl 8) or (lo.toInt() and 0xff)) } + "::/64"
        }
    }
}
