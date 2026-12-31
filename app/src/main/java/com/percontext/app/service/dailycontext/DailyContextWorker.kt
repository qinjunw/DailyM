package com.percontext.app.service.dailycontext

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.percontext.app.PerContextApplication
import com.percontext.app.domain.dailycontext.DailyContextRequest
import com.percontext.app.domain.dailycontext.DailyContextScope
import kotlinx.coroutines.CancellationException

class DailyContextWorker(
    appContext: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(appContext, workerParameters) {
    override suspend fun doWork(): Result {
        val scope = inputData.dailyContextScope() ?: return Result.failure()
        val application = applicationContext as? PerContextApplication ?: return Result.failure()
        val succeeded = executeDailyContextWorker(
            operation = { application.container.generateDailyContext(DailyContextRequest(scope, id)) },
            onFailure = { error ->
                Log.e(TAG, "Generation failed (${error.javaClass.simpleName})")
            },
        )
        return if (succeeded) Result.success() else Result.failure()
    }

    companion object {
        private const val TAG = "DailyContextWorker"
    }
}

private const val DAY_KEY = "day_key"
private const val ZONE_ID_KEY = "zone_id"
private const val INPUT_FINGERPRINT = "input_fingerprint"
private const val PROVIDER_FINGERPRINT = "provider_fingerprint"

internal fun DailyContextScope.toWorkData(): Data = Data.Builder()
    .putString(DAY_KEY, dayKey)
    .putString(ZONE_ID_KEY, zoneId)
    .putString(INPUT_FINGERPRINT, inputFingerprint)
    .putString(PROVIDER_FINGERPRINT, providerFingerprint)
    .build()

internal fun Data.dailyContextScope(): DailyContextScope? {
    val dayKey = getString(DAY_KEY)?.takeIf(String::isNotBlank) ?: return null
    val zoneId = getString(ZONE_ID_KEY)?.takeIf(String::isNotBlank) ?: return null
    return DailyContextScope(
        dayKey = dayKey,
        zoneId = zoneId,
        inputFingerprint = getString(INPUT_FINGERPRINT).orEmpty(),
        providerFingerprint = getString(PROVIDER_FINGERPRINT).orEmpty(),
    )
}

internal suspend fun executeDailyContextWorker(
    onFailure: (Throwable) -> Unit = {},
    operation: suspend () -> Unit,
): Boolean = try {
    operation()
    true
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (error: Throwable) {
    onFailure(error)
    false
}
