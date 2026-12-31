package com.percontext.app.service.recording

import com.percontext.app.data.file.AudioFileStore
import com.percontext.app.data.file.PendingAudioRecording
import com.percontext.app.data.file.PendingRecordingSaves
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.PendingSave
import com.percontext.app.domain.recording.RecordingDeletion
import com.percontext.app.domain.repository.VoiceRecordRepository
import java.io.FileInputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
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
        entries.filterNot { it.recordId == saving || it.isRegistered() }
    }.catch { error ->
        if (error is Exception && error !is CancellationException) emit(emptyList()) else throw error
    }.flowOn(ioDispatcher)

    suspend fun store(
        target: PendingAudioRecording,
        startedAtMillis: Long,
        stoppedAtMillis: Long,
    ): CompletedRecordingWriteResult = saving(target.recordId) {
        val save = PendingSave(
            recordId = target.recordId,
            audioLocation = target.audioLocation,
            startedAtMillis = startedAtMillis,
            durationMillis = (stoppedAtMillis - startedAtMillis).coerceAtLeast(0L),
        )
        val tracked = tryWrite { saves.remember(save) }
        val published = tryWrite { target.publish() }
        when {
            published && save.register() -> CompletedRecordingWriteResult.Stored
            tracked -> CompletedRecordingWriteResult.Pending
            else -> CompletedRecordingWriteResult.Unconfirmed
        }
    }

    suspend fun retry(recordId: String): Boolean = saving(recordId) {
        val existing = repository.findById(recordId)
        val save = pending(recordId) ?: return@saving existing != null
        if (existing != null) {
            if (existing.audioLocation != save.audioLocation) return@saving false
            tryWrite { saves.forget(recordId) }
            true
        } else {
            files.publishOwnedRecording(recordId, save.audioLocation) && save.register()
        }
    }

    suspend fun saveCopy(
        recordId: String,
        destination: String,
        openOutput: (String, FileInputStream) -> OutputStream?,
    ): Boolean = withContext(ioDispatcher) {
        writes.withLock {
            val save = pending(recordId) ?: return@withLock false
            if (save.audioLocation == destination || save.isRegistered()) return@withLock false
            val source = files.openOwnedRecording(recordId, save.audioLocation) ?: return@withLock false
            source.use { input ->
                val size = input.channel.size()
                if (size <= 0L) return@withLock false
                val output = openOutput(destination, input) ?: return@withLock false
                output.use { input.copyTo(it) == size }
            }
        }
    }

    suspend fun delete(
        recordId: String,
        deleteRecording: suspend (String) -> RecordingDeletion,
    ): RecordingDeletion = withContext(ioDispatcher) {
        writes.withLock {
            val save = pending(recordId)
            if (save != null && repository.findById(recordId)?.audioLocation == save.audioLocation) {
                saves.forget(recordId)
            }
            deleteRecording(recordId)
        }
    }

    private suspend fun pending(recordId: String) =
        saves.entries.first().find { it.recordId == recordId }

    private suspend fun PendingSave.isRegistered(): Boolean = try {
        repository.findById(recordId)?.audioLocation == audioLocation
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private suspend fun PendingSave.register(): Boolean {
        if (!tryWrite { repository.add(toRecord()) } && !isRegistered()) return false
        tryWrite { saves.forget(recordId) }
        return true
    }

    private inline fun tryWrite(write: () -> Unit): Boolean = try {
        write()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private suspend fun <T> saving(recordId: String, block: suspend () -> T): T = withContext(ioDispatcher) {
        writes.withLock {
            savingId.value = recordId
            try {
                block()
            } finally {
                savingId.value = null
            }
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
