package com.percontext.app.domain.dailycontext

interface DailyContextRepository {
    suspend fun find(dayKey: String): DailyContext?

    suspend fun markQueued(dayKey: String, zoneId: String, updatedAtMillis: Long)

    suspend fun markProcessing(
        dayKey: String,
        zoneId: String,
        inputFingerprint: String,
        updatedAtMillis: Long,
    )

    suspend fun saveSuccessful(context: DailyContext, sources: List<DailyContextSource>)

    suspend fun markFailed(
        dayKey: String,
        zoneId: String,
        failureCode: DailyContextFailureCode,
        updatedAtMillis: Long,
    )
}

interface DailyContextSourceRepository {
    suspend fun findBetween(startMillis: Long, endExclusiveMillis: Long): List<DailyContextSource>
}

fun interface DailyContextScheduler {
    suspend fun enqueue(dayKey: String, zoneId: String)
}
