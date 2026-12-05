package org.bocw.platform.audit

import org.bocw.platform.common.AuthenticatedPrincipal
import org.bocw.platform.common.ForbiddenException
import org.bocw.platform.common.Role
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class AuditVerifyResponse(val ok: Boolean, val rowsChecked: Long, val firstBrokenId: Long?, val reason: String?)

@RestController
@RequestMapping("/v1/admin/audit")
class AuditController(private val audit: AuditService) {

    /** Walks the whole hash chain. super_admin only; the verification itself is audited. */
    @GetMapping("/verify")
    fun verify(): AuditVerifyResponse {
        val p = SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
        if (p == null || p.role != Role.SUPER_ADMIN) throw ForbiddenException("super_admin required")
        audit.record("audit_verify", "audit_log")
        return audit.verifyChain().let { AuditVerifyResponse(it.ok, it.rowsChecked, it.firstBrokenId, it.reason) }
    }
}
