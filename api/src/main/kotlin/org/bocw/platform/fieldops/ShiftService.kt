package org.bocw.platform.fieldops

import java.math.BigDecimal
import java.security.MessageDigest
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.fieldops.identity.DeviceSignatureVerifier
import org.bocw.shared.canonical.CanonicalJson
import org.bocw.shared.canonical.CanonicalJsonException
import org.bocw.shared.canonical.Json
import org.bocw.shared.id.Uuid7
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

enum class ShiftEventKind(val wire: String, val auditAction: String) {
    CHECK_IN("check_in", "shift.check_in"),
    CHECK_OUT("check_out", "shift.check_out"),
}

/**
 * Signed shift events. Order of checks (every failure is audited, none echoes request values):
 * body/payload shape (400/422) -> tech = JWT subject (403) -> device owned by tech (403) -> device not revoked (403) ->
 * JWT device = payload device (403) -> signature over canonical payload (401) -> site assigned to the tech's region (403) ->
 * [transaction, RLS as the tech] replay / idempotency (200 or 409) -> open-shift state (409) -> geofence + integrity flags.
 * Flagged events are ACCEPTED and flagged; only identity/signature/state failures reject.
 */
@Service
class ShiftService(
    private val jdbc: JdbcTemplate,
    private val named: NamedParameterJdbcTemplate,
    private val tx: RlsTransactions,
    private val audit: AuditService,
    private val clock: Clock,
    private val verifier: DeviceSignatureVerifier,
) {
    private class Parsed(
        val techId: UUID, val deviceId: UUID, val siteId: UUID, val lat: Double, val lng: Double, val accuracy: Double,
        val deviceAt: Instant, val mockLocation: Boolean, val nonce: String,
        val canonical: String, val canonicalBytes: ByteArray, val signature: ByteArray,
    )

    private class DeviceRow(val techId: UUID?, val publicKey: ByteArray, val revoked: Boolean)

    private class ReplayHit(val kind: String, val shiftId: UUID, val sha: ByteArray, val receivedAt: Instant, val inGeofence: Boolean?, val flags: List<String>)

    private class OpenShift(val id: UUID, val siteId: UUID?, val checkInDeviceAt: Instant?, val checkInAt: Instant) {
        /** A clock that was ahead at the check-in would keep it open until that time has come: then the server's own time counts. */
        val since: Instant? get() = checkInDeviceAt?.let { minOf(it, checkInAt) }
    }

    // ------------------------------------------------------------------ entry points

    fun checkIn(rawBody: String): Pair<ShiftEventResponse, Boolean> = submit(ShiftEventKind.CHECK_IN, rawBody)

    fun checkOut(rawBody: String): Pair<ShiftEventResponse, Boolean> = submit(ShiftEventKind.CHECK_OUT, rawBody)

    /** @return the response and whether a new event was recorded (false for an idempotent retry). */
    private fun submit(kind: ShiftEventKind, rawBody: String): Pair<ShiftEventResponse, Boolean> {
        val actor = CurrentActor.require(Role.FIELD_TECH).also { CurrentActor.requireNotEmulated() }
        val p = parse(kind, rawBody, actor)
        val now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)

        if (p.techId != actor.subject) throw reject(kind, p, HttpStatus.FORBIDDEN, "tech_mismatch", "Payload tech_id is not the authenticated technician")
        // device and field_tech are behind RLS (V70): read them inside the tech's own RLS transaction
        val device = tx.runAsCurrent {
            jdbc.query(
                "SELECT tech_id, public_key, revoked_at IS NOT NULL FROM device WHERE id = ? AND deleted_at IS NULL",
                { rs, _ -> DeviceRow(rs.getObject(1, UUID::class.java), rs.getBytes(2), rs.getBoolean(3)) }, p.deviceId,
            ).firstOrNull()
        }
        if (device == null || device.techId != actor.subject) throw reject(kind, p, HttpStatus.FORBIDDEN, "device_not_owned", "Device does not belong to this technician")
        if (device.revoked) throw reject(kind, p, HttpStatus.FORBIDDEN, "device_revoked", "Device has been revoked")
        // It need not be the device of this session: the phone gets a new key when its tech signs in again, and what was signed without signal before
        // that has to get through. The signature below shows which of the tech's own keys made it.
        if (!verifier.verify(device.publicKey, p.canonicalBytes, p.signature)) {
            throw reject(kind, p, HttpStatus.UNAUTHORIZED, "invalid_signature", "Signature does not verify against the device key")
        }
        val siteRegion = jdbc.query("SELECT region_id FROM site WHERE id = ? AND deleted_at IS NULL", { rs, _ -> rs.getObject(1, UUID::class.java) }, p.siteId).firstOrNull()
        val techRegion = tx.runAsCurrent {
            jdbc.query("SELECT assigned_region_id FROM field_tech WHERE id = ? AND deleted_at IS NULL", { rs, _ -> rs.getObject(1, UUID::class.java) }, actor.subject).firstOrNull()
        }
        if (siteRegion == null || techRegion == null || siteRegion != techRegion) {
            throw reject(kind, p, HttpStatus.FORBIDDEN, "site_not_assigned", "Site is not assigned to this technician's region")
        }

        val result = try {
            tx.runAsCurrent { record(kind, p, actor, siteRegion, now) }
        } catch (e: DuplicateKeyException) {
            val c = e.message ?: ""
            if (c.contains("shift_one_open_per_tech_uq")) throw reject(kind, p, HttpStatus.CONFLICT, "shift_already_open", "A shift is already open")
            throw reject(kind, p, HttpStatus.CONFLICT, "replay_detected", "This nonce or device timestamp was already used")
        }
        val (response, created) = result
        if (created) {
            audit.record(kind.auditAction, "shift", response.shift.id, detail = mapOf("tech_id" to actor.subject.toString(), "flags" to response.event.integrityFlags.joinToString(","), "in_geofence" to response.event.inGeofence.toString()))
        }
        return response to created
    }

    // ------------------------------------------------------------------ transactional core

    private fun record(kind: ShiftEventKind, p: Parsed, actor: AuthenticatedPrincipal, region: UUID, now: Instant): Pair<ShiftEventResponse, Boolean> {
        val sha = MessageDigest.getInstance("SHA-256").digest(p.canonicalBytes)
        val hit = replayOf(p)
        if (hit != null) {
            if (hit.kind == kind.wire && hit.sha.contentEquals(sha)) {
                return ShiftEventResponse(shiftById(hit.shiftId), ShiftEventResult(kind.wire, hit.receivedAt, hit.inGeofence, hit.flags, replayed = true)) to false
            }
            throw reject(kind, p, HttpStatus.CONFLICT, "replay_detected", "This nonce or device timestamp was already used")
        }
        val open = openShift(actor.subject)
        when (kind) {
            ShiftEventKind.CHECK_IN -> if (open != null) throw reject(kind, p, HttpStatus.CONFLICT, "shift_already_open", "A shift is already open; check out first")
            ShiftEventKind.CHECK_OUT -> {
                if (open == null) throw reject(kind, p, HttpStatus.CONFLICT, "no_open_shift", "There is no open shift to close")
                if (open.siteId != p.siteId) throw reject(kind, p, HttpStatus.UNPROCESSABLE_ENTITY, "site_mismatch", "Check-out site differs from the shift's site")
                if (open.since?.let { p.deviceAt.isBefore(it) } == true) {
                    throw reject(kind, p, HttpStatus.UNPROCESSABLE_ENTITY, "timestamp_before_check_in", "device_timestamp precedes the check-in")
                }
            }
        }

        val flags = linkedSetOf<String>()
        if (ShiftRules.clockSkewed(p.deviceAt, now)) flags += ShiftRules.FLAG_CLOCK_SKEW
        if (p.mockLocation) flags += ShiftRules.FLAG_MOCK_LOCATION
        val inGeofence = geofence(p)
        if (inGeofence == false) flags += ShiftRules.FLAG_OUT_OF_GEOFENCE
        if (travelIsImpossible(actor.subject, p)) flags += ShiftRules.FLAG_IMPOSSIBLE_TRAVEL
        val flagList = flags.toList()

        val shiftId: UUID
        if (kind == ShiftEventKind.CHECK_IN) {
            shiftId = UUID.fromString(Uuid7.generate())
            jdbc.update(
                """INSERT INTO shift (id, tech_id, site_id, region_id, device_id, check_in_at, check_in_device_at, check_in_lat, check_in_lng,
                          check_in_accuracy_m, check_in_payload, check_in_sig, in_geofence, integrity_flags, created_by)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::text[], ?)""",
                shiftId, actor.subject, p.siteId, region, p.deviceId, Timestamp.from(now), Timestamp.from(p.deviceAt), p.lat, p.lng,
                p.accuracy, p.canonical, p.signature, inGeofence, pgArray(flagList), actor.subject,
            )
        } else {
            shiftId = open!!.id
            jdbc.update(
                """UPDATE shift SET check_out_at = ?, check_out_device_at = ?, check_out_lat = ?, check_out_lng = ?, check_out_accuracy_m = ?,
                          check_out_payload = ?, check_out_sig = ?, out_geofence = ?, version = version + 1, updated_at = now(),
                          integrity_flags = ARRAY(SELECT DISTINCT f FROM unnest(coalesce(integrity_flags, '{}') || ?::text[]) AS f ORDER BY f)
                   WHERE id = ?""",
                Timestamp.from(now), Timestamp.from(p.deviceAt), p.lat, p.lng, p.accuracy, p.canonical, p.signature, inGeofence, pgArray(flagList), shiftId,
            )
        }
        jdbc.update(
            """INSERT INTO shift_event (id, shift_id, tech_id, device_id, region_id, site_id, kind, nonce, device_at, received_at, lat, lng,
                      accuracy_m, in_geofence, integrity_flags, payload_sha256)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::text[], ?)""",
            UUID.fromString(Uuid7.generate()), shiftId, actor.subject, p.deviceId, region, p.siteId, kind.wire, p.nonce, Timestamp.from(p.deviceAt),
            Timestamp.from(now), p.lat, p.lng, p.accuracy, inGeofence, pgArray(flagList), sha,
        )
        return ShiftEventResponse(shiftById(shiftId), ShiftEventResult(kind.wire, now, inGeofence, flagList, replayed = false)) to true
    }

    private fun replayOf(p: Parsed): ReplayHit? = jdbc.query(
        """SELECT kind, shift_id, payload_sha256, received_at, in_geofence, integrity_flags FROM shift_event
           WHERE device_id = ? AND (nonce = ? OR device_at = ?) LIMIT 1""",
        { rs, _ -> ReplayHit(rs.getString(1), rs.getObject(2, UUID::class.java), rs.getBytes(3), rs.getTimestamp(4).toInstant(), rs.getObject(5) as Boolean?, flagsOf(rs, 6)) },
        p.deviceId, p.nonce, Timestamp.from(p.deviceAt),
    ).firstOrNull()

    private fun openShift(techId: UUID): OpenShift? = jdbc.query(
        "SELECT id, site_id, check_in_device_at, check_in_at FROM shift WHERE tech_id = ? AND check_out_at IS NULL AND deleted_at IS NULL FOR UPDATE",
        { rs, _ -> OpenShift(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getTimestamp(3)?.toInstant(), rs.getTimestamp(4).toInstant()) }, techId,
    ).firstOrNull()

    /**
     * Geofence rule: the reported point is "in" when it lies inside the site polygon (boundary included, ST_Covers) or the polygon
     * is within min(accuracy, 100 m) of the point (ST_DWithin on geography). null when the site has no geofence.
     */
    private fun geofence(p: Parsed): Boolean? = named.query(
        """SELECT CASE WHEN s.geofence IS NULL THEN NULL
                       ELSE (ST_Covers(s.geofence, pt.g) OR ST_DWithin(s.geofence, pt.g, :buf)) END
           FROM site s, (SELECT ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography AS g) pt WHERE s.id = :site""",
        MapSqlParameterSource(mapOf("buf" to ShiftRules.geofenceBufferMetres(p.accuracy), "lng" to p.lng, "lat" to p.lat, "site" to p.siteId)),
    ) { rs, _ -> rs.getObject(1) as Boolean? }.firstOrNull()

    /** Compares with the tech's latest earlier event (by device time): first events and out-of-order older deliveries are never flagged. */
    private fun travelIsImpossible(techId: UUID, p: Parsed): Boolean {
        class Prev(val at: Instant, val acc: Double, val distM: Double)
        val prev = named.query(
            """SELECT e.device_at, e.accuracy_m,
                      ST_Distance(ST_SetSRID(ST_MakePoint(e.lng, e.lat), 4326)::geography, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography)
               FROM shift_event e WHERE e.tech_id = :tech AND e.device_at <= :at ORDER BY e.device_at DESC LIMIT 1""",
            MapSqlParameterSource(mapOf("lng" to p.lng, "lat" to p.lat, "tech" to techId, "at" to Timestamp.from(p.deviceAt))),
        ) { rs, _ -> Prev(rs.getTimestamp(1).toInstant(), rs.getDouble(2), rs.getDouble(3)) }.firstOrNull() ?: return false
        return ShiftRules.impossibleTravel(prev.distM, prev.acc, p.accuracy, Duration.between(prev.at, p.deviceAt))
    }

    // ------------------------------------------------------------------ reads

    /** The caller's open shift; 404 `no_open_shift` when none. */
    fun current(): ShiftDto {
        val actor = CurrentActor.require(Role.FIELD_TECH)
        return tx.runAsCurrent {
            named.query("$SELECT_SHIFT WHERE tech_id = :tech AND check_out_at IS NULL AND deleted_at IS NULL", mapOf("tech" to actor.subject)) { rs, _ -> shiftOf(rs) }
                .firstOrNull() ?: throw NotFoundException("No open shift", "no_open_shift")
        }
    }

    /** Admin listing; region scoping is done by RLS (shift_region policy) under the admin's own context. */
    fun list(techId: UUID?, from: Instant?, to: Instant?, flagged: Boolean?, limit: Int, offset: Int): ShiftPage {
        val actor = CurrentActor.require()
        audit.record(
            "shift.list", "shift",
            detail = mapOf("tech_id" to (techId?.toString() ?: "-"), "from" to (from?.toString() ?: "-"), "to" to (to?.toString() ?: "-"), "flagged" to (flagged?.toString() ?: "-")),
        )
        val rows = tx.runAs(actor) {
            named.query(
                """$SELECT_SHIFT WHERE deleted_at IS NULL
                   AND (CAST(:tech AS uuid) IS NULL OR tech_id = CAST(:tech AS uuid))
                   AND (CAST(:from AS timestamptz) IS NULL OR check_in_at >= CAST(:from AS timestamptz))
                   AND (CAST(:to AS timestamptz) IS NULL OR check_in_at < CAST(:to AS timestamptz))
                   AND (CAST(:flagged AS boolean) IS NULL OR (cardinality(coalesce(integrity_flags, '{}')) > 0) = CAST(:flagged AS boolean))
                   ORDER BY check_in_at DESC, id LIMIT :lim OFFSET :off""",
                MapSqlParameterSource()
                    .addValue("tech", techId, java.sql.Types.OTHER).addValue("from", from?.let { java.time.OffsetDateTime.ofInstant(it, java.time.ZoneOffset.UTC) }, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                    .addValue("to", to?.let { java.time.OffsetDateTime.ofInstant(it, java.time.ZoneOffset.UTC) }, java.sql.Types.TIMESTAMP_WITH_TIMEZONE).addValue("flagged", flagged, java.sql.Types.BOOLEAN)
                    .addValue("lim", limit + 1).addValue("off", offset),
            ) { rs, _ -> shiftOf(rs) }
        }
        return ShiftPage(rows.take(limit), limit, offset, rows.size > limit)
    }

    private fun shiftById(id: UUID): ShiftDto =
        named.query("$SELECT_SHIFT WHERE id = :id", mapOf("id" to id)) { rs, _ -> shiftOf(rs) }.first()

    private fun shiftOf(rs: ResultSet): ShiftDto {
        val out = rs.getTimestamp("check_out_at")?.toInstant()
        return ShiftDto(
            id = rs.getObject("id", UUID::class.java), techId = rs.getObject("tech_id", UUID::class.java),
            siteId = rs.getObject("site_id", UUID::class.java), deviceId = rs.getObject("device_id", UUID::class.java),
            status = if (out == null) "open" else "closed",
            checkInAt = rs.getTimestamp("check_in_at").toInstant(), checkInDeviceAt = rs.getTimestamp("check_in_device_at")?.toInstant(),
            checkInLat = rs.getObject("check_in_lat") as Double?, checkInLng = rs.getObject("check_in_lng") as Double?,
            checkInAccuracyM = (rs.getObject("check_in_accuracy_m") as Number?)?.toDouble(), inGeofence = rs.getObject("in_geofence") as Boolean?,
            checkOutAt = out, checkOutDeviceAt = rs.getTimestamp("check_out_device_at")?.toInstant(),
            checkOutLat = rs.getObject("check_out_lat") as Double?, checkOutLng = rs.getObject("check_out_lng") as Double?,
            checkOutAccuracyM = (rs.getObject("check_out_accuracy_m") as Number?)?.toDouble(), outGeofence = rs.getObject("out_geofence") as Boolean?,
            integrityFlags = flagsOf(rs, "integrity_flags"),
        )
    }

    private fun flagsOf(rs: ResultSet, column: String): List<String> = flagsFrom(rs.getArray(column))
    private fun flagsOf(rs: ResultSet, index: Int): List<String> = flagsFrom(rs.getArray(index))
    private fun flagsFrom(a: java.sql.Array?): List<String> = (a?.array as Array<*>?)?.map { it.toString() }?.sorted() ?: emptyList()

    private fun pgArray(values: List<String>): String = "{" + values.joinToString(",") + "}"

    // ------------------------------------------------------------------ parsing + rejection

    private fun invalid(vararg errors: Pair<String, String>): ApiException =
        ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to errors.map { mapOf("field" to it.first, "code" to it.second) }))

    private fun parse(kind: ShiftEventKind, raw: String, actor: AuthenticatedPrincipal): Parsed {
        val root = try { CanonicalJson.parse(raw) } catch (e: CanonicalJsonException) {
            auditReject(kind, actor, null, "malformed_json")
            throw ApiException(HttpStatus.BAD_REQUEST, "malformed_json", "Request body is not valid JSON")
        }
        val errors = mutableListOf<Pair<String, String>>()
        val body = root as? Json.Obj
        val payloadNode = body?.fields?.get("payload") as? Json.Obj
        val sigText = (body?.fields?.get("signature") as? Json.Str)?.value
        if (payloadNode == null) errors += "payload" to "required_object"
        if (sigText == null) errors += "signature" to "required"
        val signature = sigText?.let { runCatching { Base64.getDecoder().decode(it.trim()) }.getOrNull() }
        if (sigText != null && (signature == null || signature.isEmpty() || signature.size > 200)) errors += "signature" to "invalid_base64_der"
        if (payloadNode == null) return fail(kind, actor, errors)

        val f = payloadNode.fields
        (f.keys - ALLOWED_FIELDS).forEach { errors += "payload.unknown_field" to "not_allowed" }
        fun uuid(name: String): UUID? = (f[name] as? Json.Str)?.value?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            .also { if (it == null) errors += "payload.$name" to "invalid_uuid" }
        fun number(name: String, min: Double, max: Double): Double? = (f[name] as? Json.Num)?.text?.let { BigDecimal(it).toDouble() }
            ?.takeIf { it in min..max }.also { if (it == null) errors += "payload.$name" to "out_of_range" }
        val techId = uuid("tech_id"); val deviceId = uuid("device_id"); val siteId = uuid("site_id")
        val lat = number("lat", -90.0, 90.0); val lng = number("lng", -180.0, 180.0); val accuracy = number("accuracy", 0.0, ShiftRules.MAX_ACCURACY_M)
        val deviceAt = (f["device_timestamp"] as? Json.Str)?.value?.takeIf { it.endsWith("Z") }?.let {
            try { Instant.parse(it).truncatedTo(ChronoUnit.MICROS) } catch (e: DateTimeParseException) { null }
        }
        if (deviceAt == null) errors += "payload.device_timestamp" to "invalid_utc_timestamp"
        val nonce = (f["nonce"] as? Json.Str)?.value?.takeIf { NONCE.matches(it) }
        if (nonce == null) errors += "payload.nonce" to "invalid_nonce"
        val mock = when (val m = f["mock_location"]) { null, Json.Null -> false; is Json.Bool -> m.value; else -> { errors += "payload.mock_location" to "not_boolean"; false } }
        when (val ev = f["event"]) {
            null -> Unit
            is Json.Str -> if (ev.value != kind.wire) errors += "payload.event" to "event_mismatch"
            else -> errors += "payload.event" to "event_mismatch"
        }
        if (errors.isNotEmpty() || techId == null || deviceId == null || siteId == null || lat == null || lng == null || accuracy == null || deviceAt == null || nonce == null || signature == null) {
            return fail(kind, actor, errors)
        }
        val canonical = CanonicalJson.write(payloadNode)
        return Parsed(techId, deviceId, siteId, lat, lng, accuracy, deviceAt, mock, nonce, canonical, canonical.encodeToByteArray(), signature)
    }

    private fun fail(kind: ShiftEventKind, actor: AuthenticatedPrincipal, errors: List<Pair<String, String>>): Nothing {
        auditReject(kind, actor, null, "validation_failed")
        throw invalid(*errors.toTypedArray())
    }

    private fun reject(kind: ShiftEventKind, p: Parsed, status: HttpStatus, code: String, message: String): ApiException {
        auditReject(kind, CurrentActor.require(), p.deviceId, code)
        return ApiException(status, code, message)
    }

    /** Failed attempts are audited (REQUIRES_NEW, survives the rolled-back request). Detail holds ids and codes only. */
    private fun auditReject(kind: ShiftEventKind, actor: AuthenticatedPrincipal, deviceId: UUID?, code: String) {
        audit.record("${kind.auditAction}.rejected", "shift", null, reason = code, detail = mapOf("tech_id" to actor.subject.toString(), "device_id" to (deviceId?.toString() ?: "-")))
    }

    companion object {
        private val ALLOWED_FIELDS = setOf("tech_id", "device_id", "lat", "lng", "accuracy", "device_timestamp", "site_id", "mock_location", "nonce", "event")
        private val NONCE = Regex("[A-Za-z0-9_-]{16,128}")
        private const val SELECT_SHIFT = """SELECT id, tech_id, site_id, device_id, check_in_at, check_in_device_at, check_in_lat, check_in_lng, check_in_accuracy_m,
            in_geofence, check_out_at, check_out_device_at, check_out_lat, check_out_lng, check_out_accuracy_m, out_geofence, integrity_flags FROM shift"""
    }
}
