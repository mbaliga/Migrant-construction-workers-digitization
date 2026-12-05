package org.bocw.platform.capture

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "bocw.capture")
data class CaptureProperties(
    /** Extracted values with a confidence below this need a human to confirm them (`needs_confirmation`). */
    val confidenceThreshold: Double = 0.85,
    val maxScans: Int = 20,
    val maxVoiceNotes: Int = 10,
    val maxFields: Int = 200,
    val maxScanBytes: Long = 15L * 1024 * 1024,
    val maxVoiceBytes: Long = 25L * 1024 * 1024,
)
