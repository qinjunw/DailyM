package com.percontext.app.feature.review

import com.percontext.app.domain.dailycontext.DailyContext
import com.percontext.app.domain.dailycontext.DailyContextRequestResult
import com.percontext.app.domain.dailycontext.DailyContextRevision
import com.percontext.app.domain.dailycontext.DailyContextScope
import com.percontext.app.domain.llm.LlmSettings
import com.percontext.app.domain.model.RecordingSummary
import kotlinx.coroutines.flow.Flow

interface ReviewFeatureGateway {
    val providerSettings: Flow<LlmSettings>

    fun dailyContext(dayKey: String): Flow<DailyContext?>

    fun contextDays(firstDay: String, endExclusive: String): Flow<List<String>>

    fun recordingsByDay(
        startMillis: Long,
        endExclusiveMillis: Long,
        zoneId: String,
    ): Flow<Map<String, List<RecordingSummary>>>

    suspend fun previousDailyContext(dayKey: String): DailyContextRevision?

    suspend fun requestDailyContext(
        dayKey: String,
        zoneId: String,
        confirmedScope: DailyContextScope? = null,
    ): DailyContextRequestResult
}
