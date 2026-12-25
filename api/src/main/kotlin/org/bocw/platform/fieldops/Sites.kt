package org.bocw.platform.fieldops

import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import java.util.UUID
import org.bocw.platform.audit.AuditService
import org.bocw.platform.common.CurrentActor
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.NotFoundException
import org.bocw.platform.common.Perms
import org.bocw.platform.common.RlsTransactions
import org.bocw.platform.common.Role
import org.bocw.platform.enrollment.PiiAccess
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SiteView(val id: UUID, val name: String, @field:Schema(allowableValues = ["construction site", "labour camp", "naka"]) val siteType: String?, val regionId: UUID, val district: String?)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class SiteRequest(val name: String = "", val siteType: String = "", @field:Schema(description = "The district. Only when the site is new; a site stays in its district") val regionId: UUID? = null)

/** The places where field techs check in. Nobody else knows them, so the office writes them down. */
@Service
class SiteService(private val named: NamedParameterJdbcTemplate, private val tx: RlsTransactions, private val audit: AuditService) {
    private companion object {
        val OFFICE = arrayOf(Role.SUPER_ADMIN, Role.STATE_ADMIN, Role.DISTRICT_COORDINATOR)
        val TYPES = setOf("construction site", "labour camp", "naka")
        const val SELECT = "SELECT s.id, s.name, s.site_type, s.region_id, r.district FROM site s JOIN region r ON r.id = s.region_id WHERE s.deleted_at IS NULL"
    }

    fun list(): List<SiteView> {
        val actor = CurrentActor.require(*OFFICE)
        if (actor.role != Role.SUPER_ADMIN && actor.regionIds.isEmpty()) return emptyList()
        return tx.runAsCurrent {
            named.query(
                "$SELECT ${if (actor.role == Role.SUPER_ADMIN) "" else "AND s.region_id IN (:mine)"} ORDER BY r.district, lower(s.name), s.id LIMIT 2000",
                MapSqlParameterSource("mine", actor.regionIds.toList()),
            ) { rs, _ -> SiteView(rs.getObject(1, UUID::class.java), rs.getString(2).orEmpty(), rs.getString(3), rs.getObject(4, UUID::class.java), rs.getString(5)) }
        }
    }

    fun add(req: SiteRequest): SiteView {
        val actor = CurrentActor.requireStaffPerm(Perms.WORK_CASES, *OFFICE)
        val region = req.regionId ?: throw PiiAccess.validation("region_id", "region_id.required")
        if (actor.role != Role.SUPER_ADMIN && region !in actor.regionIds) throw ForbiddenException("Region not permitted", "region_not_permitted")
        val (name, type) = checked(req)
        val id = UUID.fromString(org.bocw.shared.id.Uuid7.generate())
        tx.runAsCurrent {
            if (named.queryForObject("SELECT count(*) FROM region WHERE id = :r AND district IS NOT NULL", mapOf("r" to region), Int::class.java) == 0) throw PiiAccess.validation("region_id", "region_id.not_a_district")
            named.update(
                "INSERT INTO site (id, region_id, name, site_type, created_by) VALUES (:id, :region, :name, :type, :by)",
                mapOf("id" to id, "region" to region, "name" to name, "type" to type, "by" to actor.subject),
            )
        }
        audit.record("site.create", "site", id, detail = mapOf("region_id" to region.toString()))
        return list().first { it.id == id }
    }

    fun change(id: UUID, req: SiteRequest): SiteView {
        CurrentActor.requireStaffPerm(Perms.WORK_CASES, *OFFICE)
        if (list().none { it.id == id }) throw NotFoundException("Site not found", "site_not_found")
        val (name, type) = checked(req)
        tx.runAsCurrent { named.update("UPDATE site SET name = :name, site_type = :type, version = version + 1, updated_at = now() WHERE id = :id", mapOf("id" to id, "name" to name, "type" to type)) }
        audit.record("site.update", "site", id)
        return list().first { it.id == id }
    }

    private fun checked(req: SiteRequest): Pair<String, String> {
        val name = req.name.trim().replace(Regex("\\s+"), " ")
        if (name.length !in 2..120) throw PiiAccess.validation("name", "name.invalid")
        if (req.siteType !in TYPES) throw PiiAccess.validation("site_type", "site_type.invalid")
        return name to req.siteType
    }
}

@RestController
@Tag(name = "Field operations")
@SecurityRequirement(name = "bearerAuth")
class SiteController(private val sites: SiteService) {
    @GetMapping("/v1/sites")
    @Operation(summary = "The work sites of the caller's districts (office staff)", description = "Field techs get theirs with `GET /v1/sync`.")
    fun list(): List<SiteView> = sites.list()

    @PostMapping("/v1/sites")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Write down a work site, so that field techs can check in there (office staff, audit logged)", description = "422 with `errors` for a wrong name, kind or district; 403 `region_not_permitted`. A site without a map outline is not checked against the phone's place.")
    fun add(@RequestBody req: SiteRequest): SiteView = sites.add(req)

    @PutMapping("/v1/sites/{id}")
    @Operation(summary = "Put the name or the kind of a work site right (office staff, audit logged)")
    fun change(@PathVariable id: UUID, @RequestBody req: SiteRequest): SiteView = sites.change(id, req)
}
