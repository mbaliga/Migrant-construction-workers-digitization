package org.bocw.platform

import java.time.LocalDate
import java.time.ZoneId

/**
 * "Today" as the api sees it. The api works out every business date in India time, so a test must too: with a plain `LocalDate.now()` on a
 * UTC machine (GitHub's runners) the two differ from 18:30 to 24:00 UTC and date tests fail by one day.
 */
fun todayInIndia(): LocalDate = LocalDate.now(INDIA)

val INDIA: ZoneId = ZoneId.of("Asia/Kolkata")
