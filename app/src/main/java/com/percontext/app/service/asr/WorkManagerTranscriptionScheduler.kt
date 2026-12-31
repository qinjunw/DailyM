package com.percontext.app.service.asr

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import com.percontext.app.domain.asr.TranscriptionRequest
import com.percontext.app.domain.asr.TranscriptionScheduler

class WorkManagerTranscriptionScheduler(
    context: Context,
) : TranscriptionScheduler {
    private val workManager = WorkManager.getInstance(context.applicationContext)

    override suspend fun enqueue(request: TranscriptionRequest) {
        val work = OneTimeWorkRequestBuilder<LocalTranscriptionWorker>()
            .setInputData(
                Data.Builder()
                    .putString(LocalTranscriptionWorker.RECORD_ID_KEY, request.recordId)
                    .putString(LocalTranscriptionWorker.REQUEST_ID_KEY, request.requestId)
                    .build(),
            )
            .build()
        workManager.enqueueUniqueWork(
            transcriptionWorkName(request.recordId),
            TRANSCRIPTION_WORK_POLICY,
            work,
        ).await()
    }

    override suspend fun cancel(recordId: String) {
        workManager.cancelUniqueWork(transcriptionWorkName(recordId)).await()
    }
}

internal fun transcriptionWorkName(recordId: String) = "local_transcription_$recordId"

internal val TRANSCRIPTION_WORK_POLICY = ExistingWorkPolicy.REPLACE
