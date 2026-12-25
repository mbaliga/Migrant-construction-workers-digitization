package org.bocw.platform.contracts

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.bocw.platform.analytics.DashboardResponse
import org.bocw.platform.analytics.DashboardTile
import org.bocw.platform.analytics.ResultColumn
import org.bocw.platform.capture.BundleCreatedResponse
import org.bocw.platform.capture.BundleSummary
import org.bocw.platform.identity.EmulationSessionView
import org.bocw.platform.identity.EmulationStartResponse
import org.bocw.platform.identity.OidcStartResponse
import org.bocw.platform.identity.TechSummary
import org.bocw.platform.voice.ClipView
import org.bocw.platform.voice.ListenResponse
import org.bocw.platform.voice.ListenSegment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The phone apps decode these responses (apps/api-client); the samples in docs/contracts/app are what the SERVER DTOs serialise to
 * (same Jackson settings as application.yml: non-null inclusion, ISO dates). The api-client tests decode the same files, so a
 * renamed or reshaped field fails on one side or the other. Fake values only.
 */
class AppContractSamplesTest {
    private val mapper: ObjectMapper = jacksonObjectMapper().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).setSerializationInclusion(JsonInclude.Include.NON_NULL)
    private val dir: Path = listOf("../docs/contracts/app", "docs/contracts/app").map { Path.of(it) }.first { Files.isDirectory(it) }
    private val t0 = Instant.parse("2026-12-09T10:00:00Z")
    private fun id(n: Int) = UUID.fromString("0190a1b2-0000-7000-8000-%012d".format(n))

    private fun same(sample: String, dto: Any) {
        val actual = mapper.readTree(mapper.writeValueAsString(dto))
        assertEquals(mapper.readTree(Files.readString(dir.resolve(sample))), actual, "$sample differs from the server DTO; actual:\n" + mapper.writerWithDefaultPrettyPrinter().writeValueAsString(actual))
    }

    @Test
    fun `emulation start`() = same(
        "emulation_start.sample.json",
        EmulationStartResponse(
            EmulationSessionView(
                id(1).toString(), id(2).toString(), "district_coordinator", id(3).toString(), "EMP-0007", listOf(id(4).toString()),
                "Tech reports an empty worker list since Monday", "read", t0, t0.plusSeconds(600), null, null, true,
            ),
            accessToken = "eyJ.fake.token", expiresIn = 600,
        ),
    )

    @Test
    fun `a form that became a record`() = same(
        "bundle_created.sample.json",
        BundleCreatedResponse(
            BundleSummary(
                id = id(1), status = "accepted", reviewStatus = "accepted", version = 2, capturedAt = t0, receivedAt = t0.plusSeconds(5), workerId = id(2), shiftId = null, sigVerified = true,
                scanCount = 0, voiceNoteCount = 0, recordProblem = null, techCode = "EMP-0007", district = "Hyderabad",
            ),
            uploads = emptyList(),
        ),
    )

    @Test
    fun dashboard() = same(
        "dashboard.sample.json",
        DashboardResponse(
            "overview",
            listOf(
                DashboardTile(
                    "renewals_due", "Renewals due in 30 / 60 / 90 days",
                    listOf(ResultColumn("bucket", "text", "dimension"), ResultColumn("workers", "bigint", "count")),
                    listOf(listOf("30", "<10"), listOf("60", 42)), 1, false,
                ),
            ),
            listOf("category_totals"), listOf("Groups under 10 are shown as <10"), t0,
        ),
    )

    @Test
    fun listen() = same(
        "listen.sample.json",
        ListenResponse(
            "SCHOLARSHIP", "te",
            listOf(
                ListenSegment(
                    "scheme.name", "te", mapOf("scheme_code" to "SCHOLARSHIP"), "Scholarship", true,
                    ClipView(
                        id(5), "public", "ready", "te", "default", "https://storage.example.test/tts/p/abc.wav?X-Amz-Signature=fake", t0.plusSeconds(3600),
                        "audio/wav", 1800, 57600, "0".repeat(64), "ab".repeat(16), "Scholarship", null,
                    ),
                ),
                ListenSegment("listen.amount", "te", mapOf("amount" to "5000"), "Amount 5000 rupees", true, null),
            ),
        ),
    )

    @Test
    fun `tech summary`() = same(
        "tech_summary.sample.json",
        TechSummary(id(3), "EMP-0007", LocalDate.parse("2026-12-07"), 3, 14.5, true, 4, 6, 120, 12.5, 1, 9, 2),
    )

    @Test
    fun `oidc start`() = same("oidc_start.sample.json", OidcStartResponse("bm9uY2UtZmFrZQ", "YmluZGluZy1mYWtl", 600))

    @Test
    fun `the list of easy PINs that the apps show is the server's own`() {
        val refused = (0..9999).map { "%04d".format(it) }.filter { pin -> runCatching { org.bocw.platform.identity.WorkerAuthService.validatePin(pin) }.isFailure }.toSet()
        assertEquals(refused, mapper.readTree(dir.resolve("weak_pins.json").toFile()).map { it.asText() }.toSet())
    }
}
