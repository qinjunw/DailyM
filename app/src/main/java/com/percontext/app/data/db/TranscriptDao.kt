package com.percontext.app.data.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update
import com.percontext.app.domain.asr.NoSpeechRecognizedException
import com.percontext.app.domain.asr.hasValidTranscriptText

@Dao
interface TranscriptDao {
    @Query(
        """
        UPDATE records
        SET transcriptStatus = 'QUEUED', transcriptionRequestId = :requestId
        WHERE id = :recordId
          AND transcriptStatus IN ('NOT_REQUESTED', 'FAILED', 'NO_SPEECH')
        """,
    )
    suspend fun queueIfRequestable(recordId: String, requestId: String): Int

    @Query(
        """
        UPDATE records
        SET transcriptStatus = 'NOT_REQUESTED', transcriptionRequestId = NULL
        WHERE id = :recordId AND transcriptStatus IN ('QUEUED', 'PROCESSING')
        """,
    )
    suspend fun cancelIfActive(recordId: String): Int

    @Query(
        """
        UPDATE records
        SET transcriptStatus = :status,
            transcriptionRequestId = CASE
                WHEN :status IN ('QUEUED', 'PROCESSING') THEN :requestId
                ELSE NULL
            END
        WHERE id = :recordId AND transcriptionRequestId IS :requestId
          AND transcriptStatus IN ('QUEUED', 'PROCESSING')
        """,
    )
    suspend fun updateStatus(recordId: String, requestId: String?, status: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTranscript(transcript: TranscriptEntity)

    @Update
    suspend fun updateTranscript(transcript: TranscriptEntity): Int

    @Query("DELETE FROM transcript_segments WHERE transcriptId = :transcriptId")
    suspend fun deleteSegments(transcriptId: String)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSegments(segments: List<TranscriptSegmentEntity>)

    @Query("SELECT * FROM transcripts WHERE recordId = :recordId LIMIT 1")
    suspend fun findByRecordId(recordId: String): TranscriptEntity?

    @Query("SELECT * FROM transcript_segments WHERE transcriptId = :transcriptId ORDER BY position")
    suspend fun findSegments(transcriptId: String): List<TranscriptSegmentEntity>

    @Transaction
    suspend fun saveOrRepairSuccessfulTranscript(
        requestId: String?,
        transcript: TranscriptEntity,
        segments: List<TranscriptSegmentEntity>,
    ) {
        if (!hasValidTranscriptText(transcript.rawText)) throw NoSpeechRecognizedException()
        if (updateStatus(transcript.recordId, requestId, "SUCCEEDED") != 1) return
        val previous = findByRecordId(transcript.recordId)
        if (previous == null) {
            insertTranscript(transcript)
            if (segments.isNotEmpty()) insertSegments(segments)
        } else if (!hasValidTranscriptText(previous.rawText)) {
            val corrected = transcript.copy(id = previous.id, createdAtMillis = previous.createdAtMillis)
            check(updateTranscript(corrected) == 1)
            deleteSegments(previous.id)
            if (segments.isNotEmpty()) insertSegments(segments.map { it.copy(transcriptId = previous.id) })
        }
    }
}
