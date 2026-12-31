package com.percontext.app.domain.recording

import com.percontext.app.domain.asr.TranscriptionCanceller
import com.percontext.app.domain.repository.VoiceRecordRepository

enum class RecordingDeletion {
    DELETED,
    NOT_FOUND,
    AUDIO_UNCONFIRMED,
}

class DeleteRecordingUseCase(
    private val voiceRecordRepository: VoiceRecordRepository,
    private val transcriptionCanceller: TranscriptionCanceller,
) {
    suspend operator fun invoke(recordId: String): RecordingDeletion {
        transcriptionCanceller.cancel(recordId)
        return voiceRecordRepository.delete(recordId)
    }
}
