package org.bocw.platform.capture

import io.swagger.v3.oas.annotations.Hidden
import java.util.UUID
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * ml-worker endpoints (contract in docs/BUILD_BRIEF.md, golden samples in docs/contracts/). Authenticated by X-Service-Token
 * only ([ServiceTokenFilter]); hidden from the public OpenAPI. Must also be unreachable from the internet at the edge (TODO-PRODUCTION).
 */
@RestController
@Hidden
@RequestMapping("/internal/v1/jobs")
class InternalJobController(private val jobs: MlJobService) {

    @PostMapping("/claim")
    fun claim(@RequestBody req: ClaimRequest): List<ClaimedJobDto> = jobs.claim(req)

    /** Decrypted scan/audio of a job leased to the caller (header `X-Ml-Worker-Id`); never cached. */
    @GetMapping("/{jobId}/content")
    fun content(@PathVariable jobId: UUID, @RequestHeader(ServiceAuth.WORKER_HEADER, required = false) mlWorkerId: String?): ResponseEntity<ByteArray> {
        val c = jobs.content(jobId, mlWorkerId)
        return ResponseEntity.ok().contentType(runCatching { MediaType.parseMediaType(c.contentType) }.getOrDefault(MediaType.APPLICATION_OCTET_STREAM)).cacheControl(CacheControl.noStore()).body(c.bytes)
    }

    @PostMapping("/{jobId}/result")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun result(@PathVariable jobId: UUID, @RequestBody body: MlResultRequest) = jobs.result(jobId, body)
}
