package org.bocw.platform.analytics

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "bocw.analytics")
data class AnalyticsProperties(
    /** `statement_timeout` of every ask query. */
    val statementTimeoutMs: Long = 5000,
    val lockTimeoutMs: Long = 1000,
    /** Hard row limit of one ask result; one more row is fetched to know whether the result was truncated. */
    val maxRows: Int = 1000,
    /** Groups (rows) whose count is below this are shown as "<10". */
    val minCell: Int = 10,
    val maxSqlLength: Int = 4000,
    /** Rows of one CSV export. */
    val exportMaxRows: Int = 20000,
    /** Spring cron (seconds first), India time. */
    val nightlyCron: String = "0 30 2 * * *",
    /** The nightly rollup recomputes today and this many previous days of tech_daily_metrics. */
    val rollupDays: Int = 3,
    /** How long the semantic catalog read from the database is cached. */
    val catalogTtlSeconds: Long = 300,
)
