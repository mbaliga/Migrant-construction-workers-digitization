package org.bocw.platform.fieldops

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

/** Documentation-only schema of the request body (the controller reads the raw text so the signed bytes can be canonicalised). */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@Schema(description = "Signed shift event. `signature` = base64(DER ECDSA P-256 / SHA-256) over the canonical JSON bytes of `payload` (docs/signing.md).")
data class ShiftEventRequest(
    val payload: ShiftEventPayload,
    @field:Schema(description = "Base64 ASN.1 DER ECDSA signature (Android Keystore SHA256withECDSA output)") val signature: String,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@Schema(description = "Signed payload. Unknown fields are rejected. Numbers are plain JSON numbers; canonicalisation normalises their decimal text.")
data class ShiftEventPayload(
    val techId: UUID,
    val deviceId: UUID,
    @field:Schema(minimum = "-90", maximum = "90", example = "17.385044") val lat: java.math.BigDecimal,
    @field:Schema(minimum = "-180", maximum = "180", example = "78.486671") val lng: java.math.BigDecimal,
    @field:Schema(description = "Horizontal accuracy radius in metres", minimum = "0", example = "12.5") val accuracy: java.math.BigDecimal,
    @field:Schema(description = "Device clock, ISO-8601 UTC ending in Z", example = "2026-01-05T04:30:00Z") val deviceTimestamp: String,
    val siteId: UUID,
    @field:Schema(description = "Client-reported mock-location / developer-option GPS spoofing") val mockLocation: Boolean? = null,
    @field:Schema(description = "Random single-use value, 16 to 128 chars of [A-Za-z0-9_-]") val nonce: String,
    @field:Schema(description = "Optional; when present must match the endpoint (check_in / check_out): stops a signed check-in being replayed as check-out", allowableValues = ["check_in", "check_out"])
    val event: String? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ShiftDto(
    val id: UUID,
    val techId: UUID,
    val siteId: UUID?,
    val deviceId: UUID?,
    @field:Schema(allowableValues = ["open", "closed"]) val status: String,
    val checkInAt: Instant,
    val checkInDeviceAt: Instant?,
    val checkInLat: Double?,
    val checkInLng: Double?,
    val checkInAccuracyM: Double?,
    val inGeofence: Boolean?,
    val checkOutAt: Instant?,
    val checkOutDeviceAt: Instant?,
    val checkOutLat: Double?,
    val checkOutLng: Double?,
    val checkOutAccuracyM: Double?,
    val outGeofence: Boolean?,
    @field:Schema(description = "Union over check-in and check-out: clock_skew, impossible_travel, mock_location, out_of_geofence") val integrityFlags: List<String>,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ShiftEventResult(
    @field:Schema(allowableValues = ["check_in", "check_out"]) val kind: String,
    val receivedAt: Instant,
    @field:Schema(description = "omitted when the site has no geofence") val inGeofence: Boolean?,
    @field:Schema(description = "Flags raised by THIS event") val integrityFlags: List<String>,
    @field:Schema(description = "true when this exact signed event had already been accepted (idempotent retry); nothing was written") val replayed: Boolean,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ShiftEventResponse(val shift: ShiftDto, val event: ShiftEventResult)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ShiftPage(val items: List<ShiftDto>, val limit: Int, val offset: Int, val hasMore: Boolean)
