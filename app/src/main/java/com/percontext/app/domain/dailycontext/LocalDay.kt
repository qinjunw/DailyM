package com.percontext.app.domain.dailycontext

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class LocalDateRange(first: LocalDate, endExclusive: LocalDate, zoneId: String) {
    val zone: ZoneId = ZoneId.of(zoneId)
    val startMillis: Long = first.atStartOfDay(zone).toInstant().toEpochMilli()
    val endExclusiveMillis: Long = endExclusive.atStartOfDay(zone).toInstant().toEpochMilli()
}

fun localDayRange(dayKey: String, zoneId: String): LocalDateRange {
    val day = LocalDate.parse(dayKey)
    return LocalDateRange(day, day.plusDays(1), zoneId)
}

fun dayKeyAt(epochMillis: Long, zoneId: String): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.of(zoneId)).toLocalDate().toString()

private val clockTimeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

internal fun clockTimeAt(epochMillis: Long, zoneId: String): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.of(zoneId)).format(clockTimeFormat)
