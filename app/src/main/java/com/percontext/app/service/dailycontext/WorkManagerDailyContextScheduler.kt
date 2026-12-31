package com.percontext.app.service.dailycontext

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import com.percontext.app.domain.dailycontext.DailyContextRequest
import com.percontext.app.domain.dailycontext.DailyContextScheduler
import java.util.UUID

class WorkManagerDailyContextScheduler(
    context: Context,
) : DailyContextScheduler {
    private val workManager = WorkManager.getInstance(context.applicationContext)

    fun cancel(requestId: String) {
        workManager.cancelWorkById(UUID.fromString(requestId))
    }

    override suspend fun enqueue(request: DailyContextRequest) {
        val work = OneTimeWorkRequestBuilder<DailyContextWorker>()
            .setId(request.id)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setInputData(request.scope.toWorkData())
            .build()
        workManager.enqueueUniqueWork(
            dailyContextWorkName(request.scope.dayKey),
            DAILY_CONTEXT_WORK_POLICY,
            work,
        ).await()
    }
}

internal fun dailyContextWorkName(dayKey: String) = "daily_context_$dayKey"

internal val DAILY_CONTEXT_WORK_POLICY = ExistingWorkPolicy.REPLACE
