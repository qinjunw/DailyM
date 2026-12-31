package com.percontext.app.service.dailycontext

import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import com.percontext.app.domain.dailycontext.DailyContextScope
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkManagerDailyContextSchedulerTest {
    @Test
    fun `work data contains only the local day zone and two fingerprints`() {
        val scope = DailyContextScope("2026-08-27", "Asia/Hong_Kong", "a".repeat(64), "b".repeat(64))

        val data = scope.toWorkData()

        assertEquals(
            mapOf(
                "day_key" to scope.dayKey,
                "zone_id" to scope.zoneId,
                "input_fingerprint" to scope.inputFingerprint,
                "provider_fingerprint" to scope.providerFingerprint,
            ),
            data.keyValueMap,
        )
        assertEquals(scope, data.dailyContextScope())
    }

    @Test
    fun `old work retains the day and zone for failure cleanup without inventing a scope`() {
        val old = Data.Builder()
            .putString("day_key", "2026-08-27")
            .putString("zone_id", "Asia/Hong_Kong")
            .build()

        assertEquals(
            DailyContextScope("2026-08-27", "Asia/Hong_Kong", "", ""),
            old.dailyContextScope(),
        )
    }

    @Test
    fun `a new same-day request replaces work still reporting its result`() {
        assertEquals(ExistingWorkPolicy.REPLACE, DAILY_CONTEXT_WORK_POLICY)
        assertEquals("daily_context_2026-08-27", dailyContextWorkName("2026-08-27"))
    }
}
