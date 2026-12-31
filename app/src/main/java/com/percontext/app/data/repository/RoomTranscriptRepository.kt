package com.percontext.app.data.repository

import com.percontext.app.data.db.TranscriptDao
import com.percontext.app.data.db.TranscriptEntity
import com.percontext.app.data.db.TranscriptSegmentEntity
import com.percontext.app.domain.asr.TranscriptResult
import com.percontext.app.domain.asr.TranscriptionRequest
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.repository.TranscriptRepository

class RoomTranscriptRepository(
    private val transcriptDao: TranscriptDao,
    private val clock: () -> Long = System::currentTimeMillis,
) : TranscriptRepository {
    override suspend fun queueIfRequestable(request: TranscriptionRequest): Boolean =
        transcriptDao.queueIfRequestable(request.recordId, requireNotNull(request.requestId)) == 1

    override suspend fun cancelIfActive(recordId: String): Boolean =
        transcriptDao.cancelIfActive(recordId) == 1

    override suspend fun setStatus(request: TranscriptionRequest, status: TranscriptStatus): Boolean =
        transcriptDao.updateStatus(request.recordId, request.requestId, status.name) == 1

    override suspend fun saveSuccessful(request: TranscriptionRequest, result: TranscriptResult) {
        val transcriptId = "transcript_${request.recordId}"
        val now = clock()
        val transcript = TranscriptEntity(
            id = transcriptId,
            recordId = request.recordId,
            rawText = result.text,
            language = result.language,
            provider = result.provider,
            model = result.model,
            createdAtMillis = now,
            updatedAtMillis = now,
        )
        val segments = result.segments.mapIndexed { index, segment ->
            TranscriptSegmentEntity(
                id = "${transcriptId}_$index",
                transcriptId = transcriptId,
                position = index,
                startMillis = segment.startMillis,
                endMillis = segment.endMillis,
                text = segment.text,
            )
        }
        transcriptDao.saveSuccessfulTranscriptIfAbsent(request.requestId, transcript, segments)
    }
}
