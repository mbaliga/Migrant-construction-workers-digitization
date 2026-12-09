package org.bocw.platform.voice

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "bocw.voice")
data class VoiceProperties(
    /** Engine generation the clips are rendered with. Part of every cache key: change it to re-render everything (new engine, new voice model). */
    val engineLabel: String = "v1",
    /** Languages the catalog is pre-rendered in and requests may ask for. */
    val languages: List<String> = listOf("en", "te", "hi"),
    val queriesPerWorkerPerDay: Int = 20,
    /** Clips a caller may cause to be synthesised (cache misses) per day; hits are free. */
    val ttsMissesPerDay: Int = 200,
    /** Presigned GET lifetime for public clips (immutable objects named by their cache key). */
    val publicUrlTtlSeconds: Long = 3600,
    /** Presigned GET lifetime for worker-scoped clips (private, no-store). */
    val workerUrlTtlSeconds: Long = 300,
    /** Presigned PUT lifetime for a spoken question's audio. */
    val uploadTtlSeconds: Long = 600,
    val queryMaxBytes: Long = 2_000_000,
    val workerTextMaxLength: Int = 300,
    val prerenderOnStartup: Boolean = true,
)
