package org.bocw.platform.identity

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.ApiException
import org.bocw.platform.common.AppProperties
import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ConflictException
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsContext
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.crypto.BlindIndex
import org.bocw.platform.crypto.FieldCipher
import org.bocw.platform.crypto.FieldRef
import org.bocw.platform.crypto.KeyOwner
import org.bocw.platform.crypto.KeyPurpose
import org.bocw.platform.jobs.JobKind
import org.bocw.platform.jobs.JobQueue
import org.bocw.shared.id.Uuid7
import org.bocw.shared.validation.Phone
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

// ====================================================================== DTOs

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@Schema(description = "A new field tech. Starts with status `invited`; the first device enrolment makes them `active`.")
data class TechCreateRequest(
    @field:Size(max = 32) @field:Schema(description = "Omit to let the server generate one (T-123456).", example = "T-1042")
    val employeeCode: String? = null,
    @field:NotBlank @field:Size(max = 200) val fullName: String = "",
    @field:NotBlank @field:Size(max = 20) @field:Schema(example = "+919876543210", description = "Indian mobile; stored encrypted, never in lists")
    val phone: String = "",
    @field:Schema(description = "District (or state) the tech works in; coordinators may only use their own regions", requiredMode = Schema.RequiredMode.REQUIRED)
    val assignedRegionId: UUID? = null,
    @field:Size(max = 10) @field:Schema(example = "[\"te\",\"hi\"]") val languages: List<String> = emptyList(),
    @field:Schema(allowableValues = ["staff", "contract", "volunteer"]) val employmentType: String? = null,
    @field:Schema(allowableValues = ["field_tech", "supervisor", "coordinator"], defaultValue = "field_tech") val role: String? = null,
    @field:Size(max = 200) val email: String? = null,
    @field:Size(max = 100) val homeDistrict: String? = null,
    val joinedOn: LocalDate? = null,
    val reportsTo: UUID? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@Schema(description = "Partial update: absent or null fields stay as they are. `version` is required (409 `version_conflict` when stale). " +
    "`status` may move between `active` and `on_leave` only (exit has its own endpoint; `invited` ends with the first enrolment).")
data class TechPatchRequest(
    val version: Int? = null,
    @field:Size(max = 200) val fullName: String? = null,
    @field:Size(max = 20) val phone: String? = null,
    val assignedRegionId: UUID? = null,
    @field:Size(max = 10) val languages: List<String>? = null,
    @field:Schema(allowableValues = ["staff", "contract", "volunteer"]) val employmentType: String? = null,
    @field:Schema(allowableValues = ["field_tech", "supervisor", "coordinator"]) val role: String? = null,
    @field:Size(max = 200) val email: String? = null,
    @field:Size(max = 100) val homeDistrict: String? = null,
    val joinedOn: LocalDate? = null,
    val reportsTo: UUID? = null,
    @field:Schema(allowableValues = ["active", "on_leave"]) val status: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TechExitRequest(@field:NotBlank @field:Size(min = 3, max = 200) val reason: String = "")

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TechInviteRequest(
    @field:NotBlank @field:Schema(allowableValues = ["sms", "in_person"], description = "`sms`: link and code go to the tech's phone as two separate SMS. " +
        "`in_person`: the code is returned once in this response for the admin to hand over.")
    val channel: String = "",
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Field tech in lists: never the phone number.")
data class TechListItem(
    val id: String, val employeeCode: String, val fullName: String, val role: String, val status: String,
    val assignedRegionId: String?, val languages: List<String>, val employmentType: String?,
    val devicesActive: Int, val lastSeenAt: Instant?, val version: Int,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TechPage(val items: List<TechListItem>, val limit: Int, val offset: Int, val hasMore: Boolean)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class InviteSummary(val id: String, val channel: String, val deliveryStatus: String, val expiresAt: Instant, val sentAt: Instant?, val acceptedAt: Instant?)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Field tech detail (audited). `phone` is shown here only.")
data class TechDetail(
    val id: String, val employeeCode: String, val fullName: String, val role: String, val status: String,
    val assignedRegionId: String?, val languages: List<String>, val employmentType: String?,
    val phone: String?, val email: String?, val homeDistrict: String?, val joinedOn: LocalDate?, val reportsTo: String?,
    val invitedBy: String?, val exitedAt: Instant?, val devicesActive: Int, val lastSeenAt: Instant?,
    val latestInvite: InviteSummary?, val version: Int, val createdAt: Instant, val updatedAt: Instant,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TechExitResponse(val techId: String, val status: String, val devicesRevoked: Int, val tokensRevoked: Int, val codesRevoked: Int)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class TechInviteResponse(
    val inviteId: String, val techId: String, val channel: String, val deliveryStatus: String, val expiresAt: Instant,
    @field:Schema(description = "`in_person` only: the one-time enrolment code to hand over. Never returned for `sms`.")
    val code: String? = null,
    @field:Schema(description = "Deep link that opens the Field app's join screen with the employee code filled in.")
    val link: String,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class DeviceItem(
    val id: String, val techId: String?, val employeeCode: String?, val model: String?, val androidVersion: String?,
    val enrolledAt: Instant?, val lastSeenAt: Instant?, val revokedAt: Instant?,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class DevicePage(val items: List<DeviceItem>, val limit: Int, val offset: Int, val hasMore: Boolean)

// ====================================================================== service

/**
 * Field team management for admins with `manage_techs`: create (status `invited`), list, read, patch, exit and invite. Every query
 * runs inside the admin's own RLS transaction (V70), so a district coordinator only ever sees techs assigned inside their regions;
 * the region checks below only turn RLS outcomes into clearer errors. Tech phones are encrypted under the tech's own data key and
 * looked up by blind index; they never appear in lists, logs, audit detail or job payloads.
 */
@Service
class TechAdminService(
    jdbc: org.springframework.jdbc.core.JdbcTemplate,
    private val rls: RlsTransactions,
    private val cipher: FieldCipher,
    private val blind: BlindIndex,
    private val devices: TechDeviceService,
    private val tokens: TokenService,
    private val jobs: JobQueue,
    private val audit: AuditService,
    private val clock: Clock,
    private val props: AppProperties,
    private val pins: StaffPins,
) {
    private val named = NamedParameterJdbcTemplate(jdbc)

    /** Somebody new makes a PIN at the first sign-in. A PIN that is there already stays: only the Admin replaces it. */
    private fun openSetup(phone: String, by: UUID) { pins.open(blind.phone(phone)!!, by, replace = false) }

    private fun admin(): AuthenticatedPrincipal = CurrentActor.requirePerm(Perms.MANAGE_TECHS).also {
        if (it.role !in RolePermissions.ADMIN_ROLES) throw ForbiddenException("Role not permitted")
    }

    // ------------------------------------------------------------------ create

    fun create(req: TechCreateRequest): TechDetail {
        val admin = admin()
        val phone = Phone.normaliseE164(req.phone) ?: throw invalid("phone", "phone.format")
        val region = req.assignedRegionId ?: throw invalid("assigned_region_id", "assigned_region_id.required")
        val role = req.role ?: "field_tech"
        if (role !in TECH_ROLES) throw invalid("role", "role.invalid")
        if (req.employmentType != null && req.employmentType !in EMPLOYMENT_TYPES) throw invalid("employment_type", "employment_type.invalid")
        val code = req.employeeCode?.trim()?.uppercase()?.also { if (!EMPLOYEE_CODE.matches(it)) throw invalid("employee_code", "employee_code.format") }
        val languages = languages(req.languages)
        requireRegion(admin, region)
        val id = UUID.fromString(Uuid7.generate())
        var attempt = 0
        while (true) {
            val employeeCode = code ?: generatedCode()
            try {
                rls.runAs(admin) {
                    if (req.reportsTo != null) requireTech(req.reportsTo)
                    named.update(
                        """INSERT INTO field_tech (id, employee_code, full_name, phone_enc, phone_bidx, email, role, reports_to, home_district, assigned_region_id,
                                                   languages, joined_on, employment_type, status, invited_by, created_by)
                           VALUES (:id, :code, :name, :phone, :bidx, :email, :role, :reports, :home, :region, CAST(:langs AS text[]), :joined, :emp, 'invited', :admin, :admin)""",
                        MapSqlParameterSource()
                            .addValue("id", id).addValue("code", employeeCode).addValue("name", req.fullName.trim())
                            .addValue("phone", encPhone(id, phone)).addValue("bidx", blind.phone(phone)).addValue("email", req.email?.trim())
                            .addValue("role", role).addValue("reports", req.reportsTo).addValue("home", req.homeDistrict?.trim()).addValue("region", region)
                            .addValue("langs", pgTextArray(languages)).addValue("joined", req.joinedOn?.let(java.sql.Date::valueOf))
                            .addValue("emp", req.employmentType).addValue("admin", admin.subject),
                    )
                }
                break
            } catch (e: DuplicateKeyException) {
                val m = e.message.orEmpty()
                when {
                    m.contains("phone_bidx") -> throw ConflictException("A field tech with this phone number already exists", "duplicate_phone")
                    m.contains("employee_code") && code != null -> throw ConflictException("This employee code is already used", "duplicate_employee_code")
                    m.contains("employee_code") && ++attempt < 5 -> continue
                    else -> throw e
                }
            }
        }
        openSetup(phone, admin.subject)
        audit.record("tech.create", "field_tech", id, detail = mapOf("region_id" to region.toString(), "role" to role))
        return rls.runAs(admin) { detail(id) } ?: throw NotFoundException()
    }

    // ------------------------------------------------------------------ read

    fun list(status: String?, regionId: UUID?, limit: Int, offset: Int): TechPage {
        admin()
        if (status != null && status !in STATUSES) throw invalid("status", "status.invalid")
        val rows = rls.runAsCurrent {
            named.query(
                """$LIST_SELECT WHERE t.deleted_at IS NULL
                     AND (CAST(:status AS text) IS NULL OR t.status = :status)
                     AND (CAST(:region AS uuid) IS NULL OR t.assigned_region_id = :region)
                   ORDER BY t.employee_code LIMIT :limit OFFSET :offset""",
                MapSqlParameterSource().addValue("status", status).addValue("region", regionId).addValue("limit", limit + 1).addValue("offset", offset),
            ) { rs, _ -> listItem(rs) }
        }
        audit.record("tech.list", "field_tech", null, detail = mapOf("count" to minOf(rows.size, limit).toString()))
        return TechPage(rows.take(limit), limit, offset, rows.size > limit)
    }

    fun get(id: UUID): TechDetail {
        admin()
        val d = rls.runAsCurrent { detail(id) } ?: throw NotFoundException("Field tech not found", "tech_not_found")
        audit.record("tech.read", "field_tech", id)
        return d
    }

    // ------------------------------------------------------------------ patch

    fun patch(id: UUID, req: TechPatchRequest): TechDetail {
        val admin = admin()
        val version = req.version ?: throw invalid("version", "version.required")
        val phone = req.phone?.let { Phone.normaliseE164(it) ?: throw invalid("phone", "phone.format") }
        if (req.role != null && req.role !in TECH_ROLES) throw invalid("role", "role.invalid")
        if (req.employmentType != null && req.employmentType !in EMPLOYMENT_TYPES) throw invalid("employment_type", "employment_type.invalid")
        if (req.status != null && req.status !in setOf("active", "on_leave")) throw invalid("status", "status.not_settable")
        if (req.fullName != null && req.fullName.isBlank()) throw invalid("full_name", "full_name.required")
        req.assignedRegionId?.let { requireRegion(admin, it) }
        val languages = req.languages?.let(::languages)
        val changed = listOfNotNull(
            "full_name".takeIf { req.fullName != null }, "phone".takeIf { phone != null }, "assigned_region_id".takeIf { req.assignedRegionId != null },
            "languages".takeIf { languages != null }, "employment_type".takeIf { req.employmentType != null }, "role".takeIf { req.role != null },
            "email".takeIf { req.email != null }, "home_district".takeIf { req.homeDistrict != null }, "joined_on".takeIf { req.joinedOn != null },
            "reports_to".takeIf { req.reportsTo != null }, "status".takeIf { req.status != null },
        )
        var other = false
        var moves = false
        try {
            rls.runAs(admin) {
                class Cur(val version: Int, val status: String, val phone: ByteArray?, val region: UUID?)
                val cur = named.query(
                    "SELECT version, status, phone_bidx, assigned_region_id FROM field_tech WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id),
                ) { rs, _ -> Cur(rs.getInt(1), rs.getString(2), rs.getBytes(3), rs.getObject(4, UUID::class.java)) }.firstOrNull() ?: throw NotFoundException("Field tech not found", "tech_not_found")
                if (cur.version != version) throw ConflictException("The record was changed by someone else; re-read it and retry", "version_conflict", mapOf("current_version" to cur.version))
                if (req.status != null && cur.status !in setOf("active", "on_leave")) throw ConflictException("Status cannot be changed from ${cur.status}", "status_not_changeable")
                moves = req.assignedRegionId != null && req.assignedRegionId != cur.region
                other = phone != null && !org.bocw.platform.crypto.BlindIndex.equal(blind.phone(phone), cur.phone)
                if (req.reportsTo != null) { if (req.reportsTo == id) throw invalid("reports_to", "reports_to.self"); requireTech(req.reportsTo) }
                named.update(
                    """UPDATE field_tech SET
                           full_name = coalesce(:name, full_name),
                           phone_enc = CASE WHEN CAST(:phoneSet AS boolean) THEN :phone ELSE phone_enc END,
                           phone_bidx = CASE WHEN CAST(:phoneSet AS boolean) THEN :bidx ELSE phone_bidx END,
                           assigned_region_id = coalesce(:region, assigned_region_id),
                           languages = CASE WHEN CAST(:langsSet AS boolean) THEN CAST(:langs AS text[]) ELSE languages END,
                           employment_type = coalesce(:emp, employment_type), role = coalesce(:role, role), email = coalesce(:email, email),
                           home_district = coalesce(:home, home_district), joined_on = coalesce(:joined, joined_on), reports_to = coalesce(:reports, reports_to),
                           status = coalesce(:status, status), version = version + 1, updated_at = :now
                       WHERE id = :id""",
                    MapSqlParameterSource().addValue("id", id).addValue("name", req.fullName?.trim())
                        .addValue("phoneSet", phone != null).addValue("phone", phone?.let { encPhone(id, it) }).addValue("bidx", phone?.let(blind::phone))
                        .addValue("region", req.assignedRegionId).addValue("langsSet", languages != null).addValue("langs", pgTextArray(languages ?: emptyList()))
                        .addValue("emp", req.employmentType).addValue("role", req.role).addValue("email", req.email?.trim()).addValue("home", req.homeDistrict?.trim())
                        .addValue("joined", req.joinedOn?.let(java.sql.Date::valueOf)).addValue("reports", req.reportsTo).addValue("status", req.status)
                        .addValue("now", java.sql.Timestamp.from(clock.instant())),
                )
            }
        } catch (e: DuplicateKeyException) {
            if (e.message.orEmpty().contains("phone_bidx")) throw ConflictException("A field tech with this phone number already exists", "duplicate_phone")
            throw e
        }
        if (moves) rls.run(RlsContext.system()) { endShift(named.jdbcTemplate, id, java.sql.Timestamp.from(clock.instant())) }
        if (phone != null) {
            openSetup(phone, admin.subject)
            if (other) tokens.revokeForSubject("field_tech", id, "phone_changed")      // signed out; the key of a lost phone is taken away with "their phone is lost" (AccessAdmin.lostPhone)
        }
        audit.record("tech.update", "field_tech", id, detail = mapOf("fields" to changed.joinToString(",")))
        return rls.runAs(admin) { detail(id) } ?: throw NotFoundException()
    }

    // ------------------------------------------------------------------ exit

    /** Ends employment: status `exited`, every device revoked, every refresh token and open enrolment code/invite revoked. Idempotent. */
    fun exit(id: UUID, req: TechExitRequest): TechExitResponse {
        val admin = admin()
        val reason = req.reason.trim().takeIf { it.length in 3..200 } ?: throw invalid("reason", "reason.required")
        val now = java.sql.Timestamp.from(clock.instant())
        class Out(val devices: Int, val codes: Int, val already: Boolean)
        val out = rls.runAs(admin) {
            val status = named.query("SELECT status FROM field_tech WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id)) { rs, _ -> rs.getString(1) }
                .firstOrNull() ?: throw NotFoundException("Field tech not found", "tech_not_found")
            val already = status == "exited"
            if (!already) {
                named.update(
                    "UPDATE field_tech SET status = 'exited', exited_at = :now, exit_reason = :reason, version = version + 1, updated_at = :now WHERE id = :id",
                    mapOf("id" to id, "now" to now, "reason" to reason),
                )
            }
            // also on a repeat call: anything a racing enrolment created in between is revoked too
            val devs = named.update("UPDATE device SET revoked_at = :now, updated_at = :now, version = version + 1 WHERE tech_id = :id AND revoked_at IS NULL", mapOf("id" to id, "now" to now))
            val codes = named.update("UPDATE tech_enrollment_code SET revoked_at = :now WHERE tech_id = :id AND used_at IS NULL AND revoked_at IS NULL", mapOf("id" to id, "now" to now))
            named.update(
                """UPDATE tech_invite SET delivery_status = CASE WHEN delivery_status IN ('pending', 'queued') THEN 'revoked' ELSE delivery_status END,
                          code_enc = NULL, version = version + 1 WHERE tech_id = :id AND accepted_at IS NULL AND (code_enc IS NOT NULL OR delivery_status IN ('pending', 'queued'))""",
                mapOf("id" to id),
            )
            Out(devs, codes, already)
        }
        val killed = tokens.revokeForSubject("field_tech", id, "tech_exited")
        // their emulation sessions stop working at once anyway (the JWT filter checks the tech's status); close them for the record
        rls.run(RlsContext.system()) {
            named.update(
                "UPDATE emulation_session SET ended_at = :now, ended_reason = 'tech_exited', version = version + 1 WHERE tech_id = :id AND ended_at IS NULL",
                mapOf("id" to id, "now" to now),
            )
        }
        audit.record("tech.exit", "field_tech", id, reason, mapOf("devices_revoked" to out.devices.toString(), "tokens_revoked" to killed.toString(), "repeat" to out.already.toString()))
        return TechExitResponse(id.toString(), "exited", out.devices, killed, out.codes)
    }

    // ------------------------------------------------------------------ invite

    /**
     * Issues a fresh one-time enrolment code (earlier unused codes and pending invites are revoked) and records the invite.
     * `sms`: a `notification` job sends the deep link and the code as two SEPARATE SMS, so one intercepted message is not a full
     * credential; the code is kept encrypted under the tech's key only until it is sent. `in_person`: the code is returned once.
     */
    fun invite(id: UUID, req: TechInviteRequest): TechInviteResponse {
        val admin = admin()
        val channel = req.channel.trim().lowercase().takeIf { it in CHANNELS } ?: throw invalid("channel", "channel.invalid")
        val inviteId = UUID.fromString(Uuid7.generate())
        val now = java.sql.Timestamp.from(clock.instant())
        class Out(val code: TechDeviceService.IssuedCode, val employeeCode: String, val status: String)
        val out = rls.runAs(admin) {
            class T(val status: String, val code: String, val hasPhone: Boolean)
            val t = named.query("SELECT status, employee_code, phone_enc IS NOT NULL FROM field_tech WHERE id = :id AND deleted_at IS NULL FOR UPDATE", mapOf("id" to id)) { rs, _ ->
                T(rs.getString(1), rs.getString(2), rs.getBoolean(3))
            }.firstOrNull() ?: throw NotFoundException("Field tech not found", "tech_not_found")
            if (t.status !in TechDeviceService.ENROLLABLE) throw ConflictException("Only invited or active techs can be invited", "tech_not_invitable")
            if (channel == "sms" && !t.hasPhone) throw invalid("phone", "phone.required_for_sms")
            named.update(
                """UPDATE tech_invite SET delivery_status = 'revoked', code_enc = NULL, version = version + 1
                    WHERE tech_id = :id AND accepted_at IS NULL AND delivery_status IN ('pending', 'queued', 'handed_over', 'sent')""",
                mapOf("id" to id),
            )
            val code = devices.issueCode(admin, id)   // same transaction: code and invite commit together
            val status = if (channel == "sms") "queued" else "handed_over"
            named.update(
                """INSERT INTO tech_invite (id, tech_id, enrollment_code_id, channel, code_enc, delivery_status, expires_at, created_by)
                   VALUES (:id, :tech, :code, :channel, :enc, :status, :exp, :admin)""",
                MapSqlParameterSource().addValue("id", inviteId).addValue("tech", id).addValue("code", code.id).addValue("channel", channel)
                    .addValue("enc", if (channel == "sms") cipher.encryptString(KeyOwner.fieldTech(id), KeyPurpose.STAFF_DATA, FieldRef("tech_invite", "code_enc", inviteId), code.display) else null)
                    .addValue("status", status).addValue("exp", java.sql.Timestamp.from(code.expiresAt)).addValue("admin", admin.subject),
            )
            if (channel == "sms") {
                // ids only in the payload; the sender decrypts phone and code when it runs (sending is async so timing reveals nothing)
                val job = jobs.enqueue(JobKind.NOTIFICATION, mapOf("type" to TechInviteSender.TYPE, "invite_id" to inviteId.toString()), dedupeKey = "tech_invite:$inviteId")
                named.update("UPDATE tech_invite SET job_id = :job WHERE id = :id", mapOf("job" to job, "id" to inviteId))
            }
            Out(code, t.code, status)
        }
        // the same invitation opens the PIN set-up of their number, if nobody made a PIN in time
        rls.runAs(admin) { named.query("SELECT phone_bidx FROM field_tech WHERE id = :id", mapOf("id" to id)) { rs, _ -> rs.getBytes(1) }.firstOrNull() }
            ?.let { pins.open(it, admin.subject, replace = false) }
        audit.record("tech.invite", "field_tech", id, detail = mapOf("channel" to channel, "invite_id" to inviteId.toString()))
        return TechInviteResponse(
            inviteId.toString(), id.toString(), channel, out.status, out.code.expiresAt,
            code = if (channel == "in_person") out.code.display else null, link = inviteLink(props, out.employeeCode),
        )
    }

    // ------------------------------------------------------------------ devices

    fun listDevices(techId: UUID?, status: String?, limit: Int, offset: Int): DevicePage {
        val admin = CurrentActor.require()
        if (Perms.MANAGE_DEVICES !in admin.perms && Perms.MANAGE_TECHS !in admin.perms) throw ForbiddenException("Permission required")
        if (status != null && status !in setOf("active", "revoked")) throw invalid("status", "status.invalid")
        val rows = rls.runAsCurrent {
            named.query(
                """SELECT d.id, d.tech_id, t.employee_code, d.model, d.android_version, d.enrolled_at, d.last_seen_at, d.revoked_at
                     FROM device d LEFT JOIN field_tech t ON t.id = d.tech_id
                    WHERE d.deleted_at IS NULL
                      AND (CAST(:tech AS uuid) IS NULL OR d.tech_id = :tech)
                      AND (CAST(:status AS text) IS NULL OR (:status = 'active') = (d.revoked_at IS NULL))
                    ORDER BY d.enrolled_at DESC NULLS LAST, d.id LIMIT :limit OFFSET :offset""",
                MapSqlParameterSource().addValue("tech", techId).addValue("status", status).addValue("limit", limit + 1).addValue("offset", offset),
            ) { rs, _ ->
                DeviceItem(
                    rs.getObject(1, UUID::class.java).toString(), rs.getObject(2, UUID::class.java)?.toString(), rs.getString(3), rs.getString(4), rs.getString(5),
                    rs.getTimestamp(6)?.toInstant(), rs.getTimestamp(7)?.toInstant(), rs.getTimestamp(8)?.toInstant(),
                )
            }
        }
        audit.record("device.list", "device", null, detail = mapOf("count" to minOf(rows.size, limit).toString()))
        return DevicePage(rows.take(limit), limit, offset, rows.size > limit)
    }

    // ------------------------------------------------------------------ helpers

    private fun encPhone(techId: UUID, e164: String): ByteArray =
        cipher.encryptString(KeyOwner.fieldTech(techId), KeyPurpose.STAFF_DATA, FieldRef("field_tech", "phone_enc", techId), e164)

    private fun decPhone(techId: UUID, blob: ByteArray?): String? =
        blob?.let { cipher.decryptString(KeyOwner.fieldTech(techId), KeyPurpose.STAFF_DATA, FieldRef("field_tech", "phone_enc", techId), it) }

    /** Array literal for CAST(:x AS text[]); values are already restricted to [LANGUAGE] (no quotes, commas or braces). */
    private fun pgTextArray(values: List<String>): String = values.joinToString(",", "{", "}")

    private fun generatedCode(): String = "T-" + (100_000 + java.security.SecureRandom().nextInt(900_000))

    private fun languages(raw: List<String>): List<String> = raw.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().also { l ->
        if (l.size > 10 || l.any { !LANGUAGE.matches(it) }) throw invalid("languages", "languages.invalid")
    }

    /** Coordinators/state admins may only place techs in their own (expanded) regions; the region must exist. */
    private fun requireRegion(admin: AuthenticatedPrincipal, region: UUID) {
        if (admin.role != Role.SUPER_ADMIN && region !in admin.regionIds) throw ForbiddenException("Region not permitted", "region_not_permitted")
        val exists = rls.runAs(admin) { named.queryForObject("SELECT count(*) FROM region WHERE id = :id AND deleted_at IS NULL", mapOf("id" to region), Int::class.java)!! > 0 }
        if (!exists) throw invalid("assigned_region_id", "region.not_found")
    }

    private fun requireTech(id: UUID) {
        if (named.queryForObject("SELECT count(*) FROM field_tech WHERE id = :id AND deleted_at IS NULL", mapOf("id" to id), Int::class.java)!! == 0) {
            throw invalid("reports_to", "reports_to.not_found")
        }
    }

    private fun listItem(rs: ResultSet) = TechListItem(
        rs.getObject("id", UUID::class.java).toString(), rs.getString("employee_code"), rs.getString("full_name"), rs.getString("role"), rs.getString("status"),
        rs.getObject("assigned_region_id", UUID::class.java)?.toString(), stringArray(rs, "languages"), rs.getString("employment_type"),
        rs.getInt("devices_active"), rs.getTimestamp("last_seen_at")?.toInstant(), rs.getInt("version"),
    )

    /** Must run inside an RLS transaction. */
    private fun detail(id: UUID): TechDetail? = named.query(
        """SELECT t.*, (SELECT count(*) FROM device d WHERE d.tech_id = t.id AND d.revoked_at IS NULL AND d.deleted_at IS NULL) AS devices_active,
                  (SELECT max(d.last_seen_at) FROM device d WHERE d.tech_id = t.id) AS last_seen_at
             FROM field_tech t WHERE t.id = :id AND t.deleted_at IS NULL""",
        mapOf("id" to id),
    ) { rs, _ ->
        val invite = named.query(
            "SELECT id, channel, delivery_status, expires_at, sent_at, accepted_at FROM tech_invite WHERE tech_id = :id AND deleted_at IS NULL ORDER BY created_at DESC LIMIT 1",
            mapOf("id" to id),
        ) { r, _ ->
            InviteSummary(r.getObject(1, UUID::class.java).toString(), r.getString(2), r.getString(3), r.getTimestamp(4).toInstant(), r.getTimestamp(5)?.toInstant(), r.getTimestamp(6)?.toInstant())
        }.firstOrNull()
        TechDetail(
            id.toString(), rs.getString("employee_code"), rs.getString("full_name"), rs.getString("role"), rs.getString("status"),
            rs.getObject("assigned_region_id", UUID::class.java)?.toString(), stringArray(rs, "languages"), rs.getString("employment_type"),
            decPhone(id, rs.getBytes("phone_enc")), rs.getString("email"), rs.getString("home_district"), rs.getDate("joined_on")?.toLocalDate(),
            rs.getObject("reports_to", UUID::class.java)?.toString(), rs.getObject("invited_by", UUID::class.java)?.toString(), rs.getTimestamp("exited_at")?.toInstant(),
            rs.getInt("devices_active"), rs.getTimestamp("last_seen_at")?.toInstant(), invite, rs.getInt("version"),
            rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(),
        )
    }.firstOrNull()

    private fun stringArray(rs: ResultSet, column: String): List<String> =
        (rs.getArray(column)?.array as? Array<*>)?.map { it.toString() } ?: emptyList()

    private fun invalid(field: String, code: String) = ApiException(
        HttpStatus.UNPROCESSABLE_ENTITY, "validation_failed", "Request validation failed", mapOf("errors" to listOf(mapOf("field" to field, "code" to code))),
    )

    companion object {
        val TECH_ROLES = setOf("field_tech", "supervisor", "coordinator")
        val EMPLOYMENT_TYPES = setOf("staff", "contract", "volunteer")
        val STATUSES = setOf("invited", "active", "on_leave", "exited")
        val CHANNELS = setOf("sms", "in_person")
        private val EMPLOYEE_CODE = Regex("[A-Z0-9][A-Z0-9-]{2,31}")
        private val LANGUAGE = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})?")

        private const val LIST_SELECT = """SELECT t.id, t.employee_code, t.full_name, t.role, t.status, t.assigned_region_id, t.languages, t.employment_type, t.version,
                  (SELECT count(*) FROM device d WHERE d.tech_id = t.id AND d.revoked_at IS NULL AND d.deleted_at IS NULL) AS devices_active,
                  (SELECT max(d.last_seen_at) FROM device d WHERE d.tech_id = t.id) AS last_seen_at
             FROM field_tech t"""

        fun inviteLink(props: AppProperties, employeeCode: String): String =
            props.identity.inviteLinkBase.trimEnd('?') + "?e=" + java.net.URLEncoder.encode(employeeCode, Charsets.UTF_8)
    }
}

/** The office ends an open check-in of [tech], who can no longer check out by themselves. It has no signature, so nobody takes it for a check-out of their own. */
internal fun endShift(jdbc: org.springframework.jdbc.core.JdbcOperations, tech: UUID, at: java.sql.Timestamp): Int = jdbc.update(
    "UPDATE shift SET check_out_at = greatest(?, check_in_at), version = version + 1, updated_at = now() WHERE tech_id = ? AND check_out_at IS NULL AND deleted_at IS NULL", at, tech,
)
