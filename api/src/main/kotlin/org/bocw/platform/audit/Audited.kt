package org.bocw.platform.audit

import java.util.UUID
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect
import org.aspectj.lang.reflect.MethodSignature
import org.springframework.stereotype.Component

/**
 * Marks a Spring bean method that reads personal data, exports, or runs an AI query. The audit row is written BEFORE the
 * method runs (an attempted disclosure is recorded even if it later fails). [idArg] is the index of the method argument
 * holding the entity id (UUID or UUID string); -1 = none.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class Audited(val action: String, val entity: String, val idArg: Int = -1, val reason: String = "")

@Aspect
@Component
class AuditedAspect(private val audit: AuditService) {
    @Around("@annotation(org.bocw.platform.audit.Audited)")
    fun around(pjp: ProceedingJoinPoint): Any? {
        val ann = (pjp.signature as MethodSignature).method.getAnnotation(Audited::class.java)
        val id = ann.idArg.takeIf { it >= 0 }?.let { pjp.args.getOrNull(it) }?.let {
            when (it) {
                is UUID -> it
                is String -> runCatching { UUID.fromString(it) }.getOrNull()
                else -> null
            }
        }
        audit.record(ann.action, ann.entity, id, ann.reason.ifEmpty { null })
        return pjp.proceed()
    }
}
