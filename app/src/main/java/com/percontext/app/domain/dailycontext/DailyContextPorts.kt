package com.percontext.app.domain.dailycontext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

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

internal suspend fun DailyContextRepository.markCancelled(
    scope: DailyContextScope,
    cancellation: CancellationException,
    clock: () -> Long,
) {
    try {
        withContext(NonCancellable) {
            markFailed(scope.dayKey, scope.zoneId, DailyContextFailureCode.CANCELLED, clock())
        }
    } catch (cleanupFailure: Throwable) {
        if (cleanupFailure !== cancellation) cancellation.addSuppressed(cleanupFailure)
    }
}

interface DailyContextSourceRepository {
    suspend fun findBetween(startMillis: Long, endExclusiveMillis: Long): List<DailyContextSource>
}

internal suspend fun DailyContextSourceRepository.orderedSources(
    dayKey: String,
    zoneId: String,
): List<DailyContextSource> {
    val range = localDayRange(dayKey, zoneId)
    return findBetween(range.startMillis, range.endExclusiveMillis)
        .sortedWith(compareBy({ it.recordedAtMillis }, { it.recordId }, { it.transcriptId }))
        .mapIndexed { index, source -> source.copy(position = index) }
}

fun interface DailyContextScheduler {
    suspend fun enqueue(scope: DailyContextScope)
}
