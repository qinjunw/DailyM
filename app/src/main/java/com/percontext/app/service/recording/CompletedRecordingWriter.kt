package com.percontext.app.service.recording

import com.percontext.app.data.file.AudioFileStore
import com.percontext.app.data.file.PendingAudioRecording
import com.percontext.app.data.file.PendingRecordingSaves
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.PendingSave
import com.percontext.app.domain.repository.VoiceRecordRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class CompletedRecordingWriteResult {
    Stored, Pending, Unconfirmed,
}

internal class CompletedRecordingWriter(
    private val repository: VoiceRecordRepository,
    private val files: AudioFileStore,
    private val saves: PendingRecordingSaves,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val writes = Mutex()
    private val savingId = MutableStateFlow<String?>(null)
    val pendingSaves = combine(saves.entries, savingId) { entries, saving ->
        entries.filterNot { it.recordId == saving }
    }

    suspend fun store(
        target: PendingAudioRecording,
        startedAtMillis: Long,
        stoppedAtMillis: Long,
    ): CompletedRecordingWriteResult = withContext(ioDispatcher) {
        val save = PendingSave(
            recordId = target.recordId,
            audioLocation = target.audioLocation,
            startedAtMillis = startedAtMillis,
            durationMillis = (stoppedAtMillis - startedAtMillis).coerceAtLeast(0L),
        )
        writes.withLock {
            savingId.value = save.recordId
            try {
                val tracked = runCatching { saves.remember(save) }.isSuccess
                try {
                    target.publish()
                    repository.add(save.toRecord())
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    return@withLock if (tracked) CompletedRecordingWriteResult.Pending
                    else CompletedRecordingWriteResult.Unconfirmed
                }
                if (tracked) runCatching { saves.forget(save.recordId) }
                CompletedRecordingWriteResult.Stored
            } finally {
                savingId.value = null
            }
        }
    }

    suspend fun retry(recordId: String): Boolean = withContext(ioDispatcher) {
        writes.withLock {
            val existing = repository.findById(recordId)
            val save = saves.entries.first().find { it.recordId == recordId }
                ?: return@withLock existing != null
            if (existing != null) {
                if (existing.audioLocation != save.audioLocation) return@withLock false
            } else {
                if (!files.publishOwnedRecording(recordId, save.audioLocation)) return@withLock false
                repository.add(save.toRecord())
            }
            saves.forget(recordId)
            true
        }
    }
}

private fun PendingSave.toRecord() = VoiceRecord(
    id = recordId,
    createdAtMillis = startedAtMillis,
    durationMillis = durationMillis,
    audioLocation = audioLocation,
    audioCodec = "AAC-LC/M4A",
    status = RecordStatus.RECORDED,
)
