package com.percontext.app.domain.asr

import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.repository.TranscriptRepository
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class RequestTranscriptionUseCase(
    private val transcriptRepository: TranscriptRepository,
    private val transcriptionScheduler: TranscriptionScheduler,
) {
    private val scheduling = Mutex()

    suspend operator fun invoke(recordId: String): Boolean = scheduling.withLock {
        val request = TranscriptionRequest(recordId, UUID.randomUUID().toString())
        try {
            if (!transcriptRepository.queueIfRequestable(request)) return false
            transcriptionScheduler.enqueue(request)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                transcriptRepository.setStatus(request, TranscriptStatus.FAILED)
            }
            throw error
        }
        true
    }

    suspend fun cancel(recordId: String): Boolean = scheduling.withLock {
        withContext(NonCancellable) {
            if (!transcriptRepository.cancelIfActive(recordId)) return@withContext false
            transcriptionScheduler.cancel(recordId)
            true
        }
    }
}
