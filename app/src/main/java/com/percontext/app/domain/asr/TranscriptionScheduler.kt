package com.percontext.app.domain.asr

data class TranscriptionRequest(
    val recordId: String,
    val requestId: String?,
)

interface TranscriptionScheduler : TranscriptionCanceller {
    suspend fun enqueue(request: TranscriptionRequest)
}
