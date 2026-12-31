package com.percontext.app.service.dailycontext

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import com.percontext.app.domain.dailycontext.DailyContextRequest
import com.percontext.app.domain.dailycontext.DailyContextScope
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DailyContextSchedulingTest {
    @Test
    fun lateEnqueueCannotReplaceANewerRequestForTheSameDay() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = WorkManager.getInstance(context)
        val scheduler = WorkManagerDailyContextScheduler(context)
        val scope = DailyContextScope("2099-02-18", "UTC", "a".repeat(64), "b".repeat(64))
        val cancelled = DailyContextRequest(scope)
        val replacement = DailyContextRequest(scope)

        try {
            manager.cancelWorkById(cancelled.id).await()
            scheduler.enqueue(replacement)
            assertNotNull(manager.getWorkInfoById(replacement.id).get(10, TimeUnit.SECONDS))
            scheduler.enqueue(cancelled)

            val active = manager.getWorkInfoById(replacement.id).get(10, TimeUnit.SECONDS)
            assertNotNull(active)
            assertNotEquals(WorkInfo.State.CANCELLED, active?.state)
        } finally {
            manager.cancelWorkById(cancelled.id).await()
            manager.cancelWorkById(replacement.id).await()
        }
    }
}
