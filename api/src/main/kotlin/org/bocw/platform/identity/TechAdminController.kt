package org.bocw.platform.identity

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "Field team", description = "Admins manage field techs: create, invite (SMS or in person), edit, exit, and list devices. Region scoped (RLS).")
class TechAdminController(private val techs: TechAdminService) {

    @PostMapping("/v1/admin/techs")
    @PreAuthorize("hasAuthority('PERM_manage_techs')")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Create a field tech (status invited)",
        description = "Needs `manage_techs`; coordinators and state admins only inside their regions (403 `region_not_permitted`). " +
            "`employee_code` is generated (T-123456) when omitted. The phone is validated, stored encrypted under the tech's own key and indexed for " +
            "uniqueness (409 `duplicate_phone`; 409 `duplicate_employee_code`). Then call `/invite`. Audit `tech.create`.",
    )
    fun create(@Valid @RequestBody body: TechCreateRequest): TechDetail = techs.create(body)

    @GetMapping("/v1/admin/techs")
    @PreAuthorize("hasAuthority('PERM_manage_techs')")
    @Operation(
        summary = "List field techs (no phone numbers)",
        description = "Filters `status` (invited | active | on_leave | exited), `region_id`. `limit` 1-200, `offset`, `has_more`. Region scoped. Audit `tech.list` (count only).",
    )
    fun list(
        @RequestParam("status", required = false) status: String?,
        @RequestParam("region_id", required = false) regionId: UUID?,
        @RequestParam("limit", defaultValue = "50") limit: Int,
        @RequestParam("offset", defaultValue = "0") offset: Int,
    ): TechPage = techs.list(status, regionId, limit.coerceIn(1, 200), offset.coerceAtLeast(0))

    @GetMapping("/v1/admin/techs/{id}")
    @PreAuthorize("hasAuthority('PERM_manage_techs')")
    @Operation(summary = "Read one field tech (with phone)", description = "404 outside the caller's regions. Audit `tech.read`.")
    fun get(@PathVariable id: UUID): TechDetail = techs.get(id)

    @PatchMapping("/v1/admin/techs/{id}")
    @PreAuthorize("hasAuthority('PERM_manage_techs')")
    @Operation(
        summary = "Update a field tech",
        description = "Partial update with `version` (422 `version.required`; 409 `version_conflict` with `current_version` when stale). " +
            "`status` only between active and on_leave (409 `status_not_changeable` otherwise). Moving a tech to another region needs that region in the caller's regions. " +
            "Audit `tech.update` (field names only).",
    )
    fun patch(@PathVariable id: UUID, @Valid @RequestBody body: TechPatchRequest): TechDetail = techs.patch(id, body)

    @PostMapping("/v1/admin/techs/{id}/exit")
    @PreAuthorize("hasAuthority('PERM_manage_techs')")
    @Operation(
        summary = "Exit a field tech",
        description = "Status `exited`; revokes every device (their access tokens stop at once), every refresh token, unused enrolment codes, pending invites " +
            "and open emulation sessions. Idempotent. `reason` 3-200 characters. Audit `tech.exit`.",
    )
    fun exit(@PathVariable id: UUID, @Valid @RequestBody body: TechExitRequest): TechExitResponse = techs.exit(id, body)

    @PostMapping("/v1/admin/techs/{id}/invite")
    @PreAuthorize("hasAuthority('PERM_manage_techs')")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Invite a field tech: issue a one-time enrolment code",
        description = "For `invited` or `active` techs (409 `tech_not_invitable`). Revokes earlier unused codes and pending invites. " +
            "`sms`: the deep link (`https://ankita.support/join?e=<employee_code>`, base configurable) and the code are sent as TWO separate SMS by a background job " +
            "(`delivery_status` queued -> sent | failed); the code is never returned. `in_person`: the code is returned once (`code`) for the admin to hand over. " +
            "Codes are valid 24 h; the first device enrolment turns an invited tech active. Audit `tech.invite` (channel only).",
    )
    fun invite(@PathVariable id: UUID, @Valid @RequestBody body: TechInviteRequest): TechInviteResponse = techs.invite(id, body)

    @GetMapping("/v1/admin/devices")
    @PreAuthorize("hasAnyAuthority('PERM_manage_devices', 'PERM_manage_techs')")
    @Operation(
        summary = "List enrolled devices",
        description = "Region scoped through the device's tech. Filters `tech_id`, `status` (active | revoked). Never includes public keys. " +
            "`limit` 1-200, `offset`, `has_more`. Audit `device.list`.",
    )
    fun devices(
        @RequestParam("tech_id", required = false) techId: UUID?,
        @RequestParam("status", required = false) status: String?,
        @RequestParam("limit", defaultValue = "50") limit: Int,
        @RequestParam("offset", defaultValue = "0") offset: Int,
    ): DevicePage = techs.listDevices(techId, status, limit.coerceIn(1, 200), offset.coerceAtLeast(0))
}
