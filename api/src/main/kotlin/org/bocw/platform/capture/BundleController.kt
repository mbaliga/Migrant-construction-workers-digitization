package org.bocw.platform.capture

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@Tag(name = "Capture", description = "Signed capture bundles: scans and voice notes uploaded to presigned URLs, OCR/ASR results as reviewable field values.")
@SecurityRequirement(name = "bearerAuth")
class BundleController(private val bundles: BundleService, private val intake: FormIntake) {

    @PostMapping("/v1/bundles", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Create a capture bundle (field tech, device-signed, idempotent on `id`)",
        description = "`id` is a client-generated UUIDv7. `payload_hash` = SHA-256 (hex) of the canonical JSON of the body without `payload_hash` and `signature`; " +
            "`signature` = base64 DER ECDSA (device key) over the 32 raw hash bytes (docs/signing.md). 201 on creation, 200 with the existing record when the same id and payload_hash " +
            "are sent again (fresh upload URLs for files still missing). Errors: 400 `malformed_json`; 409 `payload_hash_mismatch` (same id, different payload), `bundle_id_in_use`; " +
            "422 `validation_failed`, `payload_hash_invalid`, `invalid_signature` (nothing is stored; an audit entry is written); 403 `device_required`, `device_revoked`, `device_not_owned`, `no_region_assigned`.",
        requestBody = io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = [Content(schema = Schema(implementation = BundleCreateRequest::class))]),
        responses = [ApiResponse(responseCode = "201", description = "Created"), ApiResponse(responseCode = "200", description = "Already existed (idempotent retry)")],
    )
    fun create(@RequestBody raw: String): ResponseEntity<BundleCreatedResponse> =
        bundles.create(raw).let { (body, created) -> ResponseEntity.status(if (created) HttpStatus.CREATED else HttpStatus.OK).body(intake.onArrival(body)) }

    @PostMapping("/v1/bundles/{id}/record")
    @Operation(
        summary = "Make the form a worker's record",
        description = "A form that was typed in full becomes a record by itself when it arrives (`bundle.worker_id` in the answer of POST /v1/bundles). This call is for the others, after somebody put them right " +
            "with PATCH /fields: it creates the worker, the family, the consents and the enrolment from the form in one go, and the worker can sign in. With `worker_id` the form is added to that person's record instead, with `shared_phone` it is somebody else on the same mobile. " +
            "Needs `work_cases`; a field tech finishes their own forms, the office those of its districts. Idempotent. 409 `duplicate_phone` with `existing_worker_id`, `existing_initials` and `existing_age` where the caller may see that person, `maybe_listed` with `listed` (people with a record and the same name: `worker_id`, `village`, `district`, `age`, `card_ends`, `phone_ends`; `more` when there are others: narrow it with `card_ends`; `elsewhere` when another district has one too; answer with that `worker_id`, or with `not_listed`), `other_district` with `by` (`mobile` or `name`: a person whom the caller may not see; ask the worker. If they had a record there, leave the form for somebody who sees both districts, who adds it with `worker_id`, and the record moves here), `said_before` (the form says that the worker was registered before, and nobody fits: look again with `look_for`, or answer with `not_listed`), `person_differs` with the same and `differs`, `old_mobile` with `phone_ends` (the form has no mobile and the record has one: answer with `old_mobile`), `consent_withdrawn`, `consent_missing`, `not_ready_for_acceptance`, `worker_already_attached`; 422 `validation_failed` naming the fields.",
    )
    fun record(@PathVariable id: UUID, @RequestBody(required = false) req: FormRecordRequest?): FormRecordResponse = intake.finish(id, req?.workerId, req?.samePerson == true, req?.sharedPhone == true, req?.version, req?.notListed == true, req?.cardEnds, req?.lookFor, req?.oldMobile)

    @PostMapping("/v1/bundles/{id}/uploads/complete")
    @Operation(
        summary = "Confirm that the files were uploaded (field tech)",
        description = "Verifies every file still awaiting upload by HEAD (exists, size, content type, SHA-256) and enqueues one OCR job per form scan and one ASR job per voice note. " +
            "Safe to repeat: jobs are never enqueued twice. Files that are not verified keep `awaiting_upload` and are reported with their reason.",
    )
    fun complete(@PathVariable id: UUID): UploadsCompleteResponse = bundles.completeUploads(id)

    @GetMapping("/v1/bundles")
    @Operation(summary = "List bundles (a tech's own; admins: their regions). Never contains field values.")
    fun list(
        @RequestParam("status", required = false) status: String?,
        @io.swagger.v3.oas.annotations.Parameter(description = "Only forms that are nobody's record yet") @RequestParam("open", defaultValue = "false") open: Boolean,
        @RequestParam("limit", defaultValue = "50") limit: Int,
        @RequestParam("offset", defaultValue = "0") offset: Int,
    ): BundlePage = bundles.list(status, limit.coerceIn(1, 200), offset.coerceAtLeast(0), open)

    @GetMapping("/v1/bundles/{id}")
    @Operation(
        summary = "Bundle status with extracted fields (decrypted) and voice suggestions",
        description = "Personal data: every call is audit logged. `worker.social_category` is returned as `value: null, restricted: true` unless the caller has `view_social_category`. " +
            "`needs_confirmation` marks values below the confidence threshold that nobody confirmed yet. The office needs `work_cases` for a form that is nobody's record yet, and a `reason` with `view_pii` for one that is.",
    )
    fun get(
        @PathVariable id: UUID,
        @io.swagger.v3.oas.annotations.Parameter(description = "Why the office reads a form that belongs to a worker (3 to 200 characters, logged). Without it the values are left out") @RequestParam("reason", required = false) reason: String?,
    ): BundleDetail = bundles.get(id, reason)

    @PatchMapping("/v1/bundles/{id}/fields")
    @Operation(
        summary = "Confirm or correct extracted fields",
        description = "A `value` stores a `corrected` field value (confirmed by the caller); `confirm: true` confirms the current value. `version` must be the bundle version last read (409 `version_conflict`). " +
            "`accept: true` marks the bundle accepted when it belongs to a worker (409 `no_record_yet` otherwise: use POST /record) and nothing is pending or unconfirmed (409 `not_ready_for_acceptance`). Needs `work_cases`; `consent.*` can only be changed by the field tech (403 `consent_from_worker_only`).",
    )
    fun patch(@PathVariable id: UUID, @RequestBody req: FieldsPatchRequest): FieldsPatchResponse = bundles.patchFields(id, req)

    @PutMapping("/v1/bundles/{id}/worker")
    @Operation(
        summary = "Attach the worker to a bundle captured without one",
        description = "Re-encrypts the bundle's stored values under the worker's keys and destroys the bundle key. Idempotent for the same worker; 409 `worker_already_attached` otherwise, and 409 `person_differs` as for /record.",
    )
    fun attachWorker(@PathVariable id: UUID, @RequestBody req: AttachWorkerRequest): BundleSummary = intake.attach(id, req.workerId, req.samePerson)

    @PostMapping("/v1/admin/bundles/{id}/erase")
    @Operation(
        summary = "Erase a bundle that has no worker (super_admin)",
        description = "For capture data that was never linked to a worker (worker erasure covers linked bundles). Destroys the bundle's data keys first, so " +
            "its values, scans and audio are unreadable at once, then soft deletes the rows and queues the deletion of the stored objects (a retried " +
            "background job). Needs a `reason`. 409 `bundle_linked_to_worker` when a worker is attached, 409 `checks_missing` unless the server allows it (`bocw.unlinked-bundle-erasure`: a form without a worker has nobody to give the worker's check); 404 `bundle_not_found`. Idempotent.",
    )
    fun eraseBundle(@PathVariable id: UUID, @RequestBody req: BundleEraseRequest): BundleEraseResponse = bundles.erase(id, req.reason)
}
