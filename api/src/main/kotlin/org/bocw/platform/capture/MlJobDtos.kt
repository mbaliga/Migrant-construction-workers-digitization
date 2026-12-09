package org.bocw.platform.capture

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.annotation.JsonNaming
import java.util.UUID

/** ml-worker contract (docs/BUILD_BRIEF.md). Samples shared with the ml-worker tests live in docs/contracts/. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class ClaimRequest(val workerId: String, val kinds: List<String>, val max: Int = 1)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
@JsonInclude(JsonInclude.Include.ALWAYS)
data class ClaimedJobDto(val jobId: UUID, val kind: String, val bundleId: UUID?, val attempt: Int, val payload: JsonNode)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class MlResultRequest(val status: String, val error: String? = null, val ocr: OcrResultDto? = null, val asr: AsrResultDto? = null, val tts: TtsResultDto? = null)

/** tts job result: the audio is already in the object store (presigned PUT); this describes it. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class TtsResultDto(val engine: String, val mime: String, val bytes: Long, val sha256: String, val durationMs: Long)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class OcrResultDto(val engine: String, val fields: List<OcrFieldDto>)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class OcrFieldDto(
    val fieldKey: String, val value: String, val valueEn: String? = null, val script: String? = null,
    val confidence: Double, val bbox: List<Double>? = null,
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AsrResultDto(
    val engine: String, val detectedLanguage: String, val transcriptOrig: String, val transcriptEn: String,
    val confidence: Double, val facts: List<AsrFactDto> = emptyList(),
)

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
data class AsrFactDto(val type: String, val value: JsonNode? = null, val confidence: Double)
