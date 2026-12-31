package com.percontext.app.domain.asr

import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.repository.TranscriptRepository
import com.percontext.app.domain.repository.VoiceRecordRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class TranscribeRecordUseCase(
    private val voiceRecordRepository: VoiceRecordRepository,
    private val transcriptRepository: TranscriptRepository,
    private val asrProvider: AsrProvider,
) {
    suspend operator fun invoke(request: TranscriptionRequest) {
        val record = transcriptRepository.runTranscriptionStep(request) {
            voiceRecordRepository.findById(request.recordId)
        }
        checkNotNull(record) { "Cannot transcribe missing record ${request.recordId}" }
        transcriptRepository.runTranscriptionStep(request) {
            if (record.transcriptStatus == TranscriptStatus.PROCESSING &&
                !transcriptRepository.setStatus(request, TranscriptStatus.QUEUED)
            ) return@runTranscriptionStep
            val result = asrProvider.transcribe(record.audioLocation) {
                check(transcriptRepository.setStatus(request, TranscriptStatus.PROCESSING)) {
                    "Transcription request is no longer active"
                }
            }
            currentCoroutineContext().ensureActive()
            if (!hasValidTranscriptText(result.text)) throw NoSpeechRecognizedException()
            transcriptRepository.saveSuccessful(request, result)
        }
    }
}

internal suspend fun <T> TranscriptRepository.runTranscriptionStep(
    request: TranscriptionRequest,
    operation: suspend () -> T,
): T {
    try {
        return operation()
    } catch (error: Throwable) {
        val status = when (error) {
            is CancellationException -> TranscriptStatus.NOT_REQUESTED
            is NoSpeechRecognizedException -> TranscriptStatus.NO_SPEECH
            else -> TranscriptStatus.FAILED
        }
        try {
            withContext(NonCancellable) { setStatus(request, status) }
        } catch (cleanup: Throwable) {
            if (cleanup !== error) error.addSuppressed(cleanup)
        }
        throw error
    }
}
