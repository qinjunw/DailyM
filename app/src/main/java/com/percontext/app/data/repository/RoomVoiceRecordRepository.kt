package com.percontext.app.data.repository

import com.percontext.app.data.db.RecordDao
import com.percontext.app.data.db.RecordEntity
import com.percontext.app.data.file.AudioFileStore
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.RecordingSummary
import com.percontext.app.domain.model.RecordingWindow
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.RecordingDeletion
import com.percontext.app.domain.repository.VoiceRecordRepository
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class RoomVoiceRecordRepository(
    private val recordDao: RecordDao,
    private val audioFileStore: AudioFileStore,
) : VoiceRecordRepository {
    fun observeRecent(limit: Int): Flow<RecordingWindow> = recordDao.observeRecent(limit).map { rows ->
        RecordingWindow(
            records = rows.map { it.record.toDomain() },
            totalCount = rows.firstOrNull()?.totalCount ?: 0,
        )
    }.flowOn(Dispatchers.Default)

    fun recordingsByDay(
        startMillis: Long,
        endExclusiveMillis: Long,
        zoneId: String,
    ): Flow<Map<String, List<RecordingSummary>>> {
        val zone = ZoneId.of(zoneId)
        return recordDao.observeSummaries(startMillis, endExclusiveMillis)
            .distinctUntilChanged()
            .map { rows ->
                rows.groupBy(
                    keySelector = { Instant.ofEpochMilli(it.createdAtMillis).atZone(zone).toLocalDate().toString() },
                    valueTransform = {
                        RecordingSummary(
                            recordId = it.id,
                            recordedAtMillis = it.createdAtMillis,
                            durationMillis = it.durationMillis,
                            transcriptStatus = it.transcriptStatus.toTranscriptStatus(),
                        )
                    },
                )
            }.flowOn(Dispatchers.Default)
    }

    suspend fun transcriptText(id: String): String? = recordDao.transcriptText(id)

    suspend fun audioSize(record: VoiceRecord): Long? = withContext(Dispatchers.IO) {
        try {
            audioFileStore.sizeOfOwnedFile(record.audioLocation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun add(record: VoiceRecord) {
        recordDao.insert(record.toEntity())
    }

    override suspend fun findById(id: String): VoiceRecord? =
        recordDao.findById(id)?.toDomain()

    override suspend fun delete(id: String): RecordingDeletion = withContext(Dispatchers.IO) {
        val record = recordDao.findById(id) ?: return@withContext RecordingDeletion.NOT_FOUND
        if (recordDao.deleteById(id) != 1) return@withContext RecordingDeletion.NOT_FOUND
        val removed = try {
            audioFileStore.deleteOwnedFile(record.audioLocation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (removed) RecordingDeletion.DELETED else RecordingDeletion.AUDIO_UNCONFIRMED
    }
}

private fun RecordEntity.toDomain() = VoiceRecord(
    id = id,
    createdAtMillis = createdAtMillis,
    durationMillis = durationMillis,
    audioLocation = audioLocation,
    audioCodec = audioCodec,
    status = runCatching { RecordStatus.valueOf(recordStatus) }.getOrDefault(RecordStatus.CORRUPTED),
    transcriptStatus = transcriptStatus.toTranscriptStatus(),
)

private fun String.toTranscriptStatus(): TranscriptStatus =
    runCatching { TranscriptStatus.valueOf(this) }.getOrDefault(TranscriptStatus.NOT_REQUESTED)

private fun VoiceRecord.toEntity() = RecordEntity(
    id = id,
    createdAtMillis = createdAtMillis,
    durationMillis = durationMillis,
    audioLocation = audioLocation,
    audioCodec = audioCodec,
    recordStatus = status.name,
    transcriptStatus = "NOT_REQUESTED",
    contextStatus = "NOT_REQUESTED",
)
