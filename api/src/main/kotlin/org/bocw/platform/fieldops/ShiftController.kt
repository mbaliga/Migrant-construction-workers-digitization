package org.bocw.platform.fieldops

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.time.Instant
import java.util.UUID
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

private const val SIGNING_DOC = "The signature covers the canonical JSON bytes of `payload` (sorted keys, no whitespace, normalised decimals; see docs/signing.md). " +
    "Flagged events (clock_skew, impossible_travel, mock_location, out_of_geofence) are accepted and flagged, not rejected."

@RestController
@Tag(name = "Field operations", description = "Device-signed shift check-in / check-out with geofence and integrity checks.")
@SecurityRequirement(name = "bearerAuth")
class ShiftController(private val shifts: ShiftService) {

    @PostMapping("/v1/shifts/check-in", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Check in to a site (field tech, device-signed)",
        description = SIGNING_DOC + " 201 on a new shift; 200 when the identical signed event was already accepted (idempotent retry). " +
            "Errors (problem+json): 400 `malformed_json`; 422 `validation_failed`; 401 `invalid_signature`; 403 `tech_mismatch`, `device_not_owned`, " +
            "`device_revoked`, `device_mismatch`, `site_not_assigned`; 409 `shift_already_open`, `replay_detected`.",
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = ShiftEventRequest::class))]),
        responses = [ApiResponse(responseCode = "201", description = "Shift opened"), ApiResponse(responseCode = "200", description = "Idempotent retry of an accepted event")],
    )
    fun checkIn(@RequestBody raw: String): ResponseEntity<ShiftEventResponse> = respond(shifts.checkIn(raw))

    @PostMapping("/v1/shifts/check-out", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Check out of the open shift (field tech, device-signed)",
        description = SIGNING_DOC + " Same checks as check-in; additionally the tech must have an open shift at the same site and `device_timestamp` may not precede the check-in. " +
            "Errors add 409 `no_open_shift`, 422 `site_mismatch`, 422 `timestamp_before_check_in`.",
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = ShiftEventRequest::class))]),
    )
    fun checkOut(@RequestBody raw: String): ResponseEntity<ShiftEventResponse> =
        shifts.checkOut(raw).let { (r, _) -> ResponseEntity.ok(r) }

    @GetMapping("/v1/shifts/current")
    @Operation(summary = "The authenticated tech's open shift", description = "404 `no_open_shift` when the tech is not checked in.")
    fun current(): ShiftDto = shifts.current()

    @GetMapping("/v1/admin/shifts")
    @Operation(
        summary = "List shifts (admin, region scoped by RLS)",
        description = "Super admins see everything; state admins and district coordinators only shifts whose region is in their token. " +
            "`from`/`to` filter on server check-in time (from inclusive, to exclusive). `flagged=true` = at least one integrity flag. Every call is audit logged.",
    )
    fun list(
        @RequestParam("tech_id", required = false) techId: UUID?,
        @RequestParam("from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) from: Instant?,
        @RequestParam("to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) to: Instant?,
        @RequestParam("flagged", required = false) flagged: Boolean?,
        @RequestParam("limit", defaultValue = "50") limit: Int,
        @RequestParam("offset", defaultValue = "0") offset: Int,
    ): ShiftPage = shifts.list(techId, from, to, flagged, limit.coerceIn(1, 200), offset.coerceAtLeast(0))

    private fun respond(r: Pair<ShiftEventResponse, Boolean>): ResponseEntity<ShiftEventResponse> =
        ResponseEntity.status(if (r.second) HttpStatus.CREATED else HttpStatus.OK).body(r.first)
}
