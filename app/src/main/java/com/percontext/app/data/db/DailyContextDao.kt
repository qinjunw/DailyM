package com.percontext.app.data.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update
import kotlinx.coroutines.flow.Flow

private const val CONTEXT_BY_DAY = """
    SELECT daily_contexts.*, COUNT(daily_context_sources.recordId) AS sourceCount
    FROM daily_contexts
    LEFT JOIN daily_context_sources ON daily_context_sources.dayKey = daily_contexts.dayKey
    WHERE daily_contexts.dayKey = :dayKey
    GROUP BY daily_contexts.dayKey
"""

@Dao
interface DailyContextDao {
    @Query(
        """
        SELECT dayKey FROM daily_contexts
        WHERE dayKey >= :firstDay AND dayKey < :endExclusive AND structuredJson IS NOT NULL
        ORDER BY dayKey
        """,
    )
    fun observeDays(firstDay: String, endExclusive: String): Flow<List<String>>

    @Query(CONTEXT_BY_DAY)
    fun observeDay(dayKey: String): Flow<DailyContextRow?>

    @Query("SELECT * FROM daily_contexts WHERE dayKey = :dayKey LIMIT 1")
    suspend fun findEntity(dayKey: String): DailyContextEntity?

    @Query(CONTEXT_BY_DAY)
    suspend fun find(dayKey: String): DailyContextRow?

    @Query("SELECT * FROM previous_daily_contexts WHERE dayKey = :dayKey")
    suspend fun findPrevious(dayKey: String): PreviousDailyContextEntity?

    @Query(
        """
        INSERT OR REPLACE INTO previous_daily_contexts (
            dayKey, zoneId, structuredJson, schemaVersion, providerId, model, generatedAtMillis
        )
        SELECT dayKey, zoneId, structuredJson, schemaVersion, providerId, model, generatedAtMillis
        FROM daily_contexts
        WHERE dayKey = :dayKey AND structuredJson IS NOT NULL
        """,
    )
    suspend fun retainPrevious(dayKey: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(context: DailyContextEntity): Long

    @Update
    suspend fun update(context: DailyContextEntity): Int

    @Query("DELETE FROM daily_context_sources WHERE dayKey = :dayKey")
    suspend fun deleteSources(dayKey: String)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSources(sources: List<DailyContextSourceEntity>)

    @Transaction
    suspend fun queueIfAvailable(request: DailyContextEntity): Boolean {
        if (insertIfAbsent(request) != -1L) return true
        val current = checkNotNull(findEntity(request.dayKey))
        if (current.requestId != null) return false
        val queued = if (current.structuredJson == null) request else current.copy(
            requestId = request.requestId,
            status = request.status,
            updatedAtMillis = request.updatedAtMillis,
            failureCode = null,
        )
        return update(queued) == 1
    }

    @Query(
        """
        UPDATE daily_contexts SET status = 'PROCESSING', updatedAtMillis = :updatedAtMillis
        WHERE dayKey = :dayKey AND requestId = :requestId
        """,
    )
    suspend fun markProcessing(dayKey: String, requestId: String, updatedAtMillis: Long): Int

    @Query(
        """
        UPDATE daily_contexts SET status = 'FAILED', requestId = NULL,
            failureCode = :failureCode, updatedAtMillis = :updatedAtMillis
        WHERE dayKey = :dayKey AND requestId = :requestId
        """,
    )
    suspend fun markFailed(dayKey: String, requestId: String, failureCode: String, updatedAtMillis: Long)

    @Query(
        """
        UPDATE daily_contexts SET status = 'FAILED', requestId = NULL,
            failureCode = 'CANCELLED', updatedAtMillis = :updatedAtMillis
        WHERE dayKey = :dayKey AND requestId = :requestId AND status = 'QUEUED'
        """,
    )
    suspend fun cancelQueued(dayKey: String, requestId: String, updatedAtMillis: Long): Int

    @Transaction
    suspend fun saveWithSources(
        requestId: String,
        context: DailyContextEntity,
        sources: List<DailyContextSourceEntity>,
    ) {
        if (findEntity(context.dayKey)?.requestId != requestId) return
        retainPrevious(context.dayKey)
        check(update(context) == 1) { "Cannot update daily context ${context.dayKey}" }
        deleteSources(context.dayKey)
        if (sources.isNotEmpty()) insertSources(sources)
    }
}

@Dao
interface DailyContextSourceDao {
    @Query(
        """
        SELECT
          records.id AS recordId,
          transcripts.id AS transcriptId,
          records.createdAtMillis AS recordedAtMillis,
          transcripts.rawText AS text
        FROM records
        INNER JOIN transcripts ON transcripts.recordId = records.id
        WHERE records.createdAtMillis >= :startMillis
          AND records.createdAtMillis < :endExclusiveMillis
          AND records.transcriptStatus = 'SUCCEEDED'
        ORDER BY records.createdAtMillis, records.id
        """,
    )
    suspend fun findBetween(
        startMillis: Long,
        endExclusiveMillis: Long,
    ): List<DailyTranscriptRow>
}
