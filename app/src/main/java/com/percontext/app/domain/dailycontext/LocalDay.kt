package com.percontext.app.domain.dailycontext

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class LocalDayRange(
    val startMillis: Long,
    val endExclusiveMillis: Long,
)

fun localDayRange(dayKey: String, zoneId: String): LocalDayRange {
    val zone = ZoneId.of(zoneId)
    val day = LocalDate.parse(dayKey)
    return LocalDayRange(
        startMillis = day.atStartOfDay(zone).toInstant().toEpochMilli(),
        endExclusiveMillis = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
    )
}

fun dayKeyAt(epochMillis: Long, zoneId: String): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.of(zoneId)).toLocalDate().toString()

private val clockTimeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

internal fun clockTimeAt(epochMillis: Long, zoneId: String): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.of(zoneId)).format(clockTimeFormat)
