package org.bocw.platform.fieldops.sync

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@Tag(name = "Sync", description = "Offline sync for field techs: change feed and batch push of the offline write queue.")
@SecurityRequirement(name = "bearerAuth")
class SyncController(private val pull: SyncPullService, private val push: SyncPushService) {
    @GetMapping("/v1/sync")
    @Operation(
        summary = "Pull changes in the tech's regions (field tech)",
        description = "Returns worker, dependant, nominee, enrollment and claim changes of the tech's region(s) plus scheme, scheme rule and site reference data, after the opaque `since` cursor. " +
            "Without `since` the pages form a snapshot (`initial: true`). Follow `next_cursor` while `has_more`; keep the last `next_cursor` for the next sync. `limit` 1-500 (default 200). " +
            "Each change carries the CURRENT state (`op: upsert`) or is a tombstone (`op: delete`, soft deletes and erasure). Cursors cannot skip rows even when transactions commit out of order " +
            "(rows of still-running transactions simply appear in a later page). Restricted fields (social category, Aadhaar, date of birth, addresses, bank data) are never included; " +
            "worker, dependant, nominee and enrollment rows carry `record_source` (admin_direct / admin_override = edited by the office); sites carry `geofence` as a GeoJSON Polygon (or null); " +
            "names and phone numbers of workers in the region are, and every page is audit logged (`sync.pull`). Details: docs/sync.md.",
    )
    fun pull(@RequestParam("since", required = false) since: String?, @RequestParam("limit", required = false) limit: Int?): SyncPage = pull.pull(since, limit)

    @PostMapping("/v1/sync/push")
    @Operation(
        summary = "Flush the offline write queue in one call (field tech)",
        description = "`operations`: up to 200 of `{op_id (UUIDv7), entity, entity_id, base_version, patch}`, applied in order through the same version-checked write path as PATCH/PUT. " +
            "Per-operation `status`: `applied` (`new_version`), `conflict` (stale version: nothing overwritten, `conflict_id` + `current_version`), `rejected` (`code`, `errors`: validation, permission, not found) " +
            "or `duplicate` (this `op_id` was already received: the original outcome is repeated, nothing is applied twice). The call itself answers 200 whatever the per-operation outcomes are.",
    )
    fun push(@RequestBody req: PushRequest): PushResponse = push.push(req)
}
