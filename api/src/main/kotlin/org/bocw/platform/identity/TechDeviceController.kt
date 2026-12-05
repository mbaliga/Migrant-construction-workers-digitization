package org.bocw.platform.identity

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import java.util.UUID
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.Perms
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@Tag(name = "Field tech devices", description = "Device enrolment with a one-time admin-issued code, device revocation and signature-based tech login.")
class TechDeviceController(private val devices: TechDeviceService) {

    @PostMapping("/v1/admin/techs/{id}/enrollment-code")
    @PreAuthorize("hasAuthority('PERM_manage_techs')")
    @SecurityRequirement(name = "bearerAuth")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Issue a one-time device enrolment code for a field tech",
        description = "Valid 24 hours, single use, 5 wrong attempts burn it. Issuing a new code revokes earlier unused ones. " +
            "District coordinators may only act on techs assigned inside their regions. Hand the code to the tech out of band.",
    )
    fun issueCode(@PathVariable id: UUID): EnrollmentCodeResponse = devices.issueEnrollmentCode(CurrentActor.require(), id)

    @PostMapping("/v1/devices/enroll")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Enrol a device (public key) using the one-time code",
        description = "No bearer token: the tech proves themselves with employee_code + the admin-issued enrolment_code. " +
            "`public_key` must be a base64 X.509 SubjectPublicKeyInfo of an ECDSA P-256 key (Android Keystore). " +
            "Bad/expired code is 401 `invalid_enrollment_code`; a malformed or non-P-256 key is 400 `invalid_public_key` (code not consumed).",
    )
    fun enroll(@Valid @RequestBody body: EnrollDeviceBody): EnrollDeviceResponse = devices.enroll(body)

    @PostMapping("/v1/admin/devices/{id}/revoke")
    @PreAuthorize("hasAuthority('PERM_manage_devices')")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(
        summary = "Revoke a device",
        description = "Sets revoked_at (idempotent) and kills every refresh token bound to the device; its access tokens stop working immediately. " +
            "`DELETE` on the same path does the same.",
    )
    fun revokePost(@PathVariable id: UUID): DeviceRevokedResponse = devices.revokeDevice(CurrentActor.require(), id)

    @DeleteMapping("/v1/admin/devices/{id}/revoke")
    @PreAuthorize("hasAuthority('PERM_manage_devices')")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Revoke a device (same as POST)")
    fun revokeDelete(@PathVariable id: UUID): DeviceRevokedResponse = devices.revokeDevice(CurrentActor.require(), id)

    @PostMapping("/v1/auth/tech/challenge")
    @Operation(
        summary = "Get a login challenge for a field tech",
        description = "Always answers 200 (unknown employee codes get an unusable challenge). Challenge valid 2 minutes, single use.",
    )
    fun challenge(@Valid @RequestBody body: TechChallengeBody): TechChallengeResponse = devices.challenge(body.employeeCode)

    @PostMapping("/v1/auth/tech/login")
    @Operation(
        summary = "Field tech login with a device-signed challenge",
        description = "`signature` = base64(DER SHA256withECDSA) over the UTF-8 bytes of " +
            "`bocw-tech-login/v1\\n{challenge_id}\\n{nonce}\\n{device_id}\\n{employee_code}` (nonce exactly as returned). " +
            "The JWT carries `device_id`. A revoked device that proves key possession gets 403 `device_revoked`; everything else is 401 `invalid_credentials`.",
    )
    fun login(@Valid @RequestBody body: TechLoginBody): AuthTokens = devices.login(body)
}
