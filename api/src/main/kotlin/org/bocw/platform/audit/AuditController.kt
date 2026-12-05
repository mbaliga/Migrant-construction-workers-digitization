package org.bocw.platform.audit

import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.Role
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class AuditVerifyResponse(val ok: Boolean, val rowsChecked: Long, val firstBrokenId: Long?, val reason: String?)

@RestController
@RequestMapping("/v1/admin/audit")
@Tag(name = "Admin", description = "Back-office operations that do not belong to one entity.")
@SecurityRequirement(name = "bearerAuth")
class AuditController(private val audit: AuditService) {

    /** Walks the whole hash chain. super_admin only; the verification itself is audited. */
    @GetMapping("/verify")
    @Operation(
        summary = "Verify the audit-log hash chain (super_admin)",
        description = "Recomputes every row hash in id order and checks the prev_hash links. `ok=false` names the first broken row. The verification itself is audited. " +
            "Cost grows with the table: run it off-peak (see docs/TODO-PRODUCTION.md for partition-wise verification).",
    )
    fun verify(): AuditVerifyResponse {
        val p = SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
        if (p == null || p.role != Role.SUPER_ADMIN) throw ForbiddenException("super_admin required")
        audit.record("audit_verify", "audit_log")
        return audit.verifyChain().let { AuditVerifyResponse(it.ok, it.rowsChecked, it.firstBrokenId, it.reason) }
    }
}
