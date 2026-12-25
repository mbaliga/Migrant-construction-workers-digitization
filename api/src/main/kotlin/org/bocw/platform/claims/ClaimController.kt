package org.bocw.platform.claims

import com.fasterxml.jackson.databind.ObjectMapper
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.util.UUID
import org.bocw.platform.fieldops.sync.ConflictService
import org.bocw.platform.fieldops.sync.IfMatch
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

private const val VERSION_NOTE = "`version` (body field or `If-Match` header) is required. A stale version answers 409 `version_conflict` with `current_version` and `conflict_id`; " +
    "nothing is overwritten and the change is kept as a conflict review item (`/v1/admin/conflicts`)."

@RestController
@Tag(name = "Claims", description = "Claims against schemes: create, status machine, follow-ups, stale list. Region scoped by row-level security.")
@SecurityRequirement(name = "bearerAuth")
class ClaimController(private val claims: ClaimService, private val conflicts: ConflictService, private val mapper: ObjectMapper) {

    @PostMapping("/v1/claims")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Create a claim (draft)",
        description = "Field tech, admin (region) or the worker for themselves. The scheme must be `active` for the worker (eligibility) - 422 `scheme_not_active`; an admin may pass `override_reason` " +
            "(audit logged as `claim.eligibility_override`). `claimant_type` worker | nominee | dependant; a nominee/dependant id must belong to THIS worker (422 `claimant.invalid`). " +
            "Death benefits (nominee-only schemes) need a nominee of a `deceased` worker. 409 `claim_exists` while another claim for the scheme is open. Queues an eligibility recompute (chip `claim_in_progress`).",
    )
    fun create(@RequestBody req: ClaimCreateRequest): ClaimView = claims.create(req)

    @GetMapping("/v1/claims/{id}")
    @Operation(summary = "Get a claim")
    fun get(@PathVariable id: UUID): ClaimView = claims.get(id)

    @GetMapping("/v1/claims")
    @Operation(summary = "List claims (region scoped, paginated)", description = "Filters `status`, `worker_id`; `open=true` gives only what still waits (draft, filed, under review), longest waiting first. For staff each claim says whose it is, by initials. `limit` 1-200 (default 50), `offset`; `has_more` tells whether another page exists. Newest first.")
    fun list(
        @RequestParam("status", required = false) status: String?, @RequestParam("worker_id", required = false) workerId: UUID?,
        @RequestParam("limit", defaultValue = "50") limit: Int, @RequestParam("offset", defaultValue = "0") offset: Int,
        @RequestParam("open", defaultValue = "false") open: Boolean,
    ): ClaimPage = claims.list(status, workerId, limit.coerceIn(1, 200), offset.coerceAtLeast(0), open)

    @GetMapping("/v1/claims/stale")
    @Operation(
        summary = "Claims stuck for more than N days (admins)",
        description = "Open claims (`filed`, `under_review`) filed more than `days` (default 30) days ago, oldest first, with `days_open` and `days_since_followup` so coordinators know whom to chase. Region scoped; audit logged.",
    )
    fun stale(
        @RequestParam("days", defaultValue = "30") days: Int, @RequestParam("limit", defaultValue = "50") limit: Int, @RequestParam("offset", defaultValue = "0") offset: Int,
    ): StaleClaimPage = claims.stale(days.coerceIn(1, 3650), limit.coerceIn(1, 200), offset.coerceAtLeast(0))

    @PatchMapping("/v1/claims/{id}")
    @Operation(
        summary = "Update claim fields (version checked)",
        description = VERSION_NOTE + " Fields: `amount_inr`, `board_ref_no`, `claimant_type`/`claimant_id` (draft only). A `status` in the body follows the same rules as the status endpoint. A paid claim is frozen (422 `claim_closed`).",
    )
    fun patch(@PathVariable id: UUID, @RequestBody req: ClaimUpdateRequest, @RequestHeader("If-Match", required = false) ifMatch: String?): ClaimView = write(id, req, ifMatch)

    @PatchMapping("/v1/claims/{id}/status")
    @Operation(
        summary = "Move a claim through the status machine (version checked)",
        description = VERSION_NOTE + " Transitions: draft -> filed (tech/admin; sets `filed_on`) -> under_review (admin) -> paid (admin; needs `amount_inr` and `board_ref_no`) | rejected (admin; `reason`). " +
            "filed -> draft (recall), filed -> rejected, rejected -> under_review (reopen: admin, `reason`). paid is final. 422 `invalid_transition`, 403 `transition_not_permitted`. Every change queues an eligibility recompute.",
    )
    fun status(@PathVariable id: UUID, @RequestBody req: ClaimUpdateRequest, @RequestHeader("If-Match", required = false) ifMatch: String?): ClaimView {
        if (req.status == null) throw org.bocw.platform.enrollment.PiiAccess.validation("status", "status.required")
        return write(id, req, ifMatch)
    }

    private fun write(id: UUID, req: ClaimUpdateRequest, ifMatch: String?): ClaimView {
        val r = req.copy(version = IfMatch.resolve(ifMatch, req.version))
        val patch = (mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(r) as com.fasterxml.jackson.databind.node.ObjectNode).also { n ->
            n.remove("version"); n.fieldNames().asSequence().toList().forEach { f -> if (n.get(f).isNull) n.remove(f) }
        }
        return conflicts.guard("claim", id, r.version, patch) { claims.update(id, r) }
    }

    @DeleteMapping("/v1/claims/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Take away a claim that was only started (staff)", description = "Draft claims only (422 `claim_not_draft`), with a `reason`. The benefit can be asked for again.")
    fun drop(@PathVariable id: UUID, @RequestParam("reason") reason: String) = claims.drop(id, reason)

    @PostMapping("/v1/claims/{id}/followups")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        summary = "Record a follow-up (field tech, admin)",
        description = "Appends a follow-up (time = now, `outcome`, optional encrypted `note`) and moves `last_followup_at` forward. `version` (or If-Match) is optional here and checked when given: " +
            "a follow-up never overwrites anything, so concurrent follow-ups are both kept. 422 `claim_not_filed` for a draft.",
    )
    fun followup(@PathVariable id: UUID, @RequestBody req: FollowupRequest, @RequestHeader("If-Match", required = false) ifMatch: String?): FollowupResponse {
        val r = req.copy(version = IfMatch.resolve(ifMatch, req.version))
        return claims.addFollowup(id, r)
    }

    @GetMapping("/v1/claims/{id}/followups")
    @Operation(summary = "List the follow-ups of a claim (audit logged)", description = "Notes are decrypted for field techs; admins get them only with `reason` and `view_pii`.")
    fun followups(@PathVariable id: UUID, @RequestParam("reason", required = false) reason: String?): List<FollowupView> = claims.listFollowups(id, reason)
}
