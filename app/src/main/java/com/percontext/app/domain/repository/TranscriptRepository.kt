package com.percontext.app.domain.repository

import com.percontext.app.domain.asr.TranscriptResult
import com.percontext.app.domain.asr.TranscriptionRequest
import com.percontext.app.domain.model.TranscriptStatus

interface TranscriptRepository {
    suspend fun queueIfRequestable(request: TranscriptionRequest): Boolean

    suspend fun cancelIfActive(recordId: String): Boolean

    suspend fun setStatus(request: TranscriptionRequest, status: TranscriptStatus): Boolean

    suspend fun saveSuccessful(request: TranscriptionRequest, result: TranscriptResult)
}
