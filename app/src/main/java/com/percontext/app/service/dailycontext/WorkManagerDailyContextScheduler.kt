package com.percontext.app.service.dailycontext

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import com.percontext.app.domain.dailycontext.DailyContextScheduler
import com.percontext.app.domain.dailycontext.DailyContextScope

class WorkManagerDailyContextScheduler(
    context: Context,
) : DailyContextScheduler {
    private val workManager = WorkManager.getInstance(context.applicationContext)

    override suspend fun enqueue(scope: DailyContextScope) {
        val request = OneTimeWorkRequestBuilder<DailyContextWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setInputData(scope.toWorkData())
            .build()
        workManager.enqueueUniqueWork(
            dailyContextWorkName(scope.dayKey),
            DAILY_CONTEXT_WORK_POLICY,
            request,
        ).await()
    }
}

internal fun dailyContextWorkName(dayKey: String) = "daily_context_$dayKey"

internal val DAILY_CONTEXT_WORK_POLICY = ExistingWorkPolicy.KEEP
