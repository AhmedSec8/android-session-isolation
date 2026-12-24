package com.ahmedsec8.sessionisolation.clientreport

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** When and where a run started. Read once, so every part of the record names the same moment. */
class RunStart(val variant: String, private val now: ZonedDateTime = ZonedDateTime.now()) {
    val runId: String = "run-${now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))}-$variant"
    val startedAt: String = now.truncatedTo(ChronoUnit.SECONDS).toOffsetDateTime().toString()
    val timeZone: String = now.zone.id
}

val TEST_COMPUTER: String =
    "Java ${System.getProperty("java.version")}, Kotlin ${KotlinVersion.CURRENT}, ${System.getProperty("os.name")}"
