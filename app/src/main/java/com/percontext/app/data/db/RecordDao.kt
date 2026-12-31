package com.percontext.app.data.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface RecordDao {
    @Query(
        """
        SELECT records.*, (SELECT COUNT(*) FROM records) AS totalCount
        FROM records
        ORDER BY createdAtMillis DESC, id DESC
        LIMIT :limit
        """,
    )
    fun observeRecent(limit: Int): Flow<List<RecordListRow>>

    @Query(
        """
        SELECT id, createdAtMillis, durationMillis, transcriptStatus
        FROM records
        WHERE createdAtMillis >= :startMillis AND createdAtMillis < :endExclusiveMillis
        ORDER BY createdAtMillis DESC, id DESC
        """,
    )
    fun observeSummaries(startMillis: Long, endExclusiveMillis: Long): Flow<List<RecordSummaryRow>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: RecordEntity)

    @Query("SELECT * FROM records WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): RecordEntity?

    @Query("SELECT rawText FROM transcripts WHERE recordId = :id LIMIT 1")
    suspend fun transcriptText(id: String): String?

    @Query("DELETE FROM records WHERE id = :id")
    suspend fun deleteById(id: String): Int
}
