package com.percontext.app.domain.model

data class VoiceRecord(
    val id: String,
    val createdAtMillis: Long,
    val durationMillis: Long,
    val audioLocation: String,
    val audioCodec: String,
    val status: RecordStatus,
    val transcriptStatus: TranscriptStatus = TranscriptStatus.NOT_REQUESTED,
)

data class RecordingSummary(
    val recordId: String,
    val recordedAtMillis: Long,
    val durationMillis: Long,
    val transcriptStatus: TranscriptStatus,
)

data class RecordingWindow(
    val records: List<VoiceRecord>,
    val totalCount: Int,
)

enum class RecordStatus {
    RECORDING,
    RECORDED,
    CORRUPTED,
}

enum class TranscriptStatus {
    NOT_REQUESTED,
    QUEUED,
    PROCESSING,
    SUCCEEDED,
    NO_SPEECH,
    FAILED;

    val isActive: Boolean get() = this == QUEUED || this == PROCESSING
}
