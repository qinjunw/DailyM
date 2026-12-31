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

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(context: DailyContextEntity): Long

    @Update
    suspend fun update(context: DailyContextEntity): Int

    @Query("DELETE FROM daily_context_sources WHERE dayKey = :dayKey")
    suspend fun deleteSources(dayKey: String)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSources(sources: List<DailyContextSourceEntity>)

    @Transaction
    suspend fun upsert(context: DailyContextEntity) {
        if (insertIfAbsent(context) == -1L) {
            check(update(context) == 1) { "Cannot update daily context ${context.dayKey}" }
        }
    }

    @Transaction
    suspend fun saveWithSources(
        context: DailyContextEntity,
        sources: List<DailyContextSourceEntity>,
    ) {
        upsert(context)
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
