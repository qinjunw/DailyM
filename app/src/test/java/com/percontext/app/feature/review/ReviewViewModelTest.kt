package com.percontext.app.feature.review

import com.percontext.app.domain.dailycontext.DailyContext
import com.percontext.app.domain.dailycontext.DailyContextApproval
import com.percontext.app.domain.dailycontext.DailyContextContent
import com.percontext.app.domain.dailycontext.DailyContextRequestResult
import com.percontext.app.domain.dailycontext.DailyContextRequestResult.ConfirmationRequired
import com.percontext.app.domain.dailycontext.DailyContextRevision
import com.percontext.app.domain.dailycontext.DailyContextScope
import com.percontext.app.domain.dailycontext.DailyContextSelection
import com.percontext.app.domain.dailycontext.DailyContextStatus
import com.percontext.app.domain.dailycontext.LocalDateRange
import com.percontext.app.domain.dailycontext.dayKeyAt
import com.percontext.app.domain.dailycontext.localDayRange
import com.percontext.app.domain.llm.LlmSettings
import com.percontext.app.domain.model.RecordingSummary
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.feature.record.MainDispatcherRule
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Calendar
import java.util.TimeZone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReviewViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `calendar projects every recording and its transcript state into the selected local day`() = runTest {
        val instant = hongKongInstant(2026, Calendar.AUGUST, 27)
        val gateway = FakeReviewGateway(
            recordings = listOf(
                RecordingSummary(
                    recordId = "record_1",
                    recordedAtMillis = instant,
                    durationMillis = 60_000L,
                    transcriptStatus = TranscriptStatus.SUCCEEDED,
                ),
                RecordingSummary(
                    recordId = "record_2",
                    recordedAtMillis = instant + 1_000L,
                    durationMillis = 30_000L,
                    transcriptStatus = TranscriptStatus.NOT_REQUESTED,
                ),
            ),
        )
        val viewModel = ReviewViewModel(
            gateway = gateway,
            timeProvider = MutableReviewTimeProvider(
                ReviewTimeSnapshot(instant, "Asia/Hong_Kong"),
            ),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }

        assertEquals("2026-08-27", viewModel.uiState.value.selectedDayKey)
        assertEquals(1, viewModel.uiState.value.selectedTranscriptCount)
        assertEquals(2, viewModel.uiState.value.days.single { it.cell.day == 27 }.recordingCount)
        assertEquals(
            listOf("record_2", "record_1"),
            viewModel.uiState.value.selectedRecordings.map(RecordingSummary::recordId),
        )
        assertEquals(
            TranscriptStatus.NOT_REQUESTED,
            viewModel.uiState.value.selectedRecordings.first().transcriptStatus,
        )

        val shown = viewModel.uiState.value
        gateway.providerSettings.value = LlmSettings(hasApiKey = true)
        viewModel.requestDailyContext(shown)
        assertEquals(DailyContextSelection(setOf("record_1"), shown.providerSettings), gateway.requests.single().third)
    }

    private val emptySelection = DailyContextSelection(emptySet(), LlmSettings())

    @Test
    fun `manual generation delegates the selected day and device zone`() = runTest {
        val instant = hongKongInstant(2026, Calendar.AUGUST, 27)
        val gateway = FakeReviewGateway(emptyList())
        val viewModel = ReviewViewModel(
            gateway,
            MutableReviewTimeProvider(ReviewTimeSnapshot(instant, "Asia/Hong_Kong")),
        )

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
        viewModel.selectDay("2026-08-12")
        viewModel.requestDailyContext(viewModel.uiState.value)

        assertEquals(
            listOf(Triple("2026-08-12", "Asia/Hong_Kong", emptySelection)),
            gateway.requests,
        )
    }

    @Test
    fun `confirmation applies only to the scope shown to the user`() = runTest {
        val instant = hongKongInstant(2026, Calendar.AUGUST, 27)
        val scope = DailyContextScope("2026-08-27", "Asia/Hong_Kong", "input", "provider")
        val confirmation = ConfirmationRequired(
            scope, 2, "自定义服务", "https://example.org/v1", "test-model", false,
        )
        val changed = confirmation.copy(scope = scope.copy(inputFingerprint = "changed"), changedAgain = true)
        val gateway = FakeReviewGateway(
            requestResults = ArrayDeque(
                listOf(
                    confirmation,
                    changed,
                    DailyContextRequestResult.QUEUED,
                ),
            ),
        )
        val viewModel = ReviewViewModel(
            gateway,
            MutableReviewTimeProvider(ReviewTimeSnapshot(instant, "Asia/Hong_Kong")),
        )

        viewModel.requestDailyContext(viewModel.uiState.value)

        assertEquals(confirmation, viewModel.regenerationConfirmation.value)
        assertEquals(
            listOf(Triple("2026-08-27", "Asia/Hong_Kong", emptySelection)),
            gateway.requests,
        )

        viewModel.confirmRegeneration(scope)
        assertEquals(changed, viewModel.regenerationConfirmation.value)
        viewModel.confirmRegeneration(scope)
        assertEquals(changed, viewModel.regenerationConfirmation.value)
        viewModel.confirmRegeneration(changed.scope)

        assertEquals(null, viewModel.regenerationConfirmation.value)
        assertEquals(
            listOf(
                Triple("2026-08-27", "Asia/Hong_Kong", emptySelection),
                Triple("2026-08-27", "Asia/Hong_Kong", scope),
                Triple("2026-08-27", "Asia/Hong_Kong", changed.scope),
            ),
            gateway.requests,
        )
    }

    @Test
    fun `a stale day or processing request cannot be cancelled from the waiting action`() = runTest {
        val gateway = FakeReviewGateway()
        val day = "2026-08-27"
        val zone = "Asia/Hong_Kong"
        val viewModel = ReviewViewModel(gateway) { reviewTime(2026, Calendar.AUGUST, 27, 12, 0, zone) }
        val waiting = DailyContext(
            dayKey = day, zoneId = zone, content = null, structuredJson = null, providerId = null,
            model = null, status = DailyContextStatus.QUEUED, inputFingerprint = null, sourceCount = 0,
            generatedAtMillis = null, updatedAtMillis = 0L, requestId = "shown",
        )
        viewModel.cancelWaiting(waiting)
        viewModel.cancelWaiting(waiting.copy(status = DailyContextStatus.PROCESSING))
        viewModel.cancelWaiting(waiting.copy(requestId = null))
        viewModel.selectDay("2026-08-28")
        viewModel.cancelWaiting(waiting)
        assertEquals(listOf(day to "shown"), gateway.cancelRequests)
        assertTrue(gateway.requests.isEmpty())
    }

    @Test
    fun `changing day or dismissing the dialog discards the pending confirmation`() = runTest {
        val scope = DailyContextScope("2026-08-27", "Asia/Hong_Kong", "input", "provider")
        val confirmation = ConfirmationRequired(
            scope, 1, "自定义服务", "https://example.org/v1", "test-model", false,
        )
        val gateway = FakeReviewGateway(
            requestResults = ArrayDeque(listOf(confirmation, confirmation)),
        )
        val viewModel = ReviewViewModel(
            gateway,
            MutableReviewTimeProvider(reviewTime(2026, Calendar.AUGUST, 27, 12, 0, scope.zoneId)),
        )

        viewModel.requestDailyContext(viewModel.uiState.value)
        viewModel.dismissRegenerationConfirmation()
        viewModel.confirmRegeneration(scope)
        viewModel.requestDailyContext(viewModel.uiState.value)
        viewModel.selectDay("2026-08-28")
        viewModel.confirmRegeneration(scope)

        assertEquals(null, viewModel.regenerationConfirmation.value)
        assertEquals(listOf(emptySelection, emptySelection), gateway.requests.map { it.third })
    }

    @Test
    fun `resume after month end aligns visible month selected day and today marker`() = runTest {
        val timeProvider = MutableReviewTimeProvider(
            reviewTime(2026, Calendar.JANUARY, 31, 23, 59, "Asia/Hong_Kong"),
        )
        val viewModel = ReviewViewModel(FakeReviewGateway(emptyList()), timeProvider)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }

        timeProvider.current = reviewTime(
            2026,
            Calendar.FEBRUARY,
            1,
            0,
            1,
            "Asia/Hong_Kong",
        )
        viewModel.onScreenResumed()

        assertEquals(CalendarMonth(2026, Calendar.FEBRUARY), viewModel.uiState.value.month)
        assertEquals("2026-02-01", viewModel.uiState.value.selectedDayKey)
        assertEquals("2026-02-01", viewModel.uiState.value.todayDayKey)
    }

    @Test
    fun `resume on the same local day and zone preserves a manually selected day`() = runTest {
        val timeProvider = MutableReviewTimeProvider(
            reviewTime(2026, Calendar.AUGUST, 27, 8, 0, "Asia/Hong_Kong"),
        )
        val viewModel = ReviewViewModel(FakeReviewGateway(emptyList()), timeProvider)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
        viewModel.selectDay("2026-08-12")

        timeProvider.current = reviewTime(
            2026,
            Calendar.AUGUST,
            27,
            22,
            0,
            "Asia/Hong_Kong",
        )
        viewModel.onScreenResumed()

        assertEquals("2026-08-12", viewModel.uiState.value.selectedDayKey)
        assertEquals(CalendarMonth(2026, Calendar.AUGUST), viewModel.uiState.value.month)
    }

    @Test
    fun `month navigation refreshes today without skipping the next visible month`() = runTest {
        val timeProvider = MutableReviewTimeProvider(
            reviewTime(2026, Calendar.JANUARY, 31, 23, 59, "Asia/Hong_Kong"),
        )
        val viewModel = ReviewViewModel(FakeReviewGateway(emptyList()), timeProvider)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }

        timeProvider.current = reviewTime(
            2026,
            Calendar.FEBRUARY,
            1,
            0,
            1,
            "Asia/Hong_Kong",
        )
        viewModel.nextMonth()

        assertEquals(CalendarMonth(2026, Calendar.FEBRUARY), viewModel.uiState.value.month)
        assertEquals("2026-02-01", viewModel.uiState.value.selectedDayKey)
        assertEquals("2026-02-01", viewModel.uiState.value.todayDayKey)
    }

    @Test
    fun `timezone change regroups recordings into the displayed local day`() = runTest {
        val recordedAt = reviewTime(
            2026,
            Calendar.AUGUST,
            31,
            23,
            30,
            "UTC",
        ).epochMillis
        val timeProvider = MutableReviewTimeProvider(
            ReviewTimeSnapshot(recordedAt, "UTC"),
        )
        val gateway = FakeReviewGateway(
            recordings = listOf(
                RecordingSummary(
                    recordId = "record_1",
                    recordedAtMillis = recordedAt,
                    durationMillis = 30_000L,
                    transcriptStatus = TranscriptStatus.SUCCEEDED,
                ),
            ),
        )
        val viewModel = ReviewViewModel(gateway, timeProvider)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
        assertEquals("2026-08-31", viewModel.uiState.value.selectedDayKey)

        timeProvider.current = ReviewTimeSnapshot(recordedAt, "Asia/Tokyo")
        viewModel.onScreenResumed()

        assertEquals("2026-09-01", viewModel.uiState.value.selectedDayKey)
        assertEquals("Asia/Tokyo", viewModel.uiState.value.zoneId)
        assertEquals(1, viewModel.uiState.value.selectedTranscriptCount)
        assertEquals(
            listOf("record_1"),
            viewModel.uiState.value.selectedRecordings.map(RecordingSummary::recordId),
        )
    }

    @Test
    fun `saving settings keeps the selected day and a stale day action cannot send another day`() = runTest {
        val gateway = FakeReviewGateway()
        val instant = hongKongInstant(2026, Calendar.AUGUST, 27)
        val viewModel = ReviewViewModel(gateway) { ReviewTimeSnapshot(instant, "Asia/Hong_Kong") }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
        val stale = viewModel.uiState.value
        viewModel.selectDay("2026-08-22")
        assertEquals(null, viewModel.uiState.value.providerName)
        gateway.providerSettings.value = LlmSettings(hasApiKey = true)
        viewModel.onScreenResumed()
        assertEquals("2026-08-22", viewModel.uiState.value.selectedDayKey)
        assertEquals("DeepSeek", viewModel.uiState.value.providerName)
        viewModel.requestDailyContext(stale)
        assertEquals(0, gateway.requests.size)
        viewModel.requestDailyContext(viewModel.uiState.value)
        assertEquals("2026-08-22", gateway.requests.single().first)
        assertEquals(1, gateway.readMonths.size)
    }

    @Test
    fun `a tap on the previous month while loading cannot change the new selection`() = runTest {
        val gateway = FakeReviewGateway()
        val instant = hongKongInstant(2026, Calendar.AUGUST, 27)
        val viewModel = ReviewViewModel(gateway) { ReviewTimeSnapshot(instant, "Asia/Hong_Kong") }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
        val loading = CompletableDeferred<Unit>()
        gateway.beforeMonth = { loading.await() }
        viewModel.nextMonth()
        assertEquals("2026-08-27", viewModel.uiState.value.selectedDayKey)
        viewModel.selectDay("2026-08-22")
        loading.complete(Unit)

        assertEquals("2026-09-01", viewModel.uiState.value.selectedDayKey)
        assertFalse("2026-08-22" in gateway.readDays)
    }

    @Test
    fun `switching days keeps the monthly query and switching months uses local midnights`() = runTest {
        val zone = "America/New_York"
        val gateway = FakeReviewGateway()
        val clock = MutableReviewTimeProvider(reviewTime(2026, Calendar.MARCH, 7, 12, 0, zone))
        val viewModel = ReviewViewModel(gateway, clock)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
        viewModel.selectDay("2026-03-08")
        viewModel.selectDay("2026-03-09")
        assertEquals(listOf("2026-03-07", "2026-03-08", "2026-03-09"), gateway.readDays)
        assertEquals(listOf("2026-03-01" to "2026-04-01"), gateway.readMarkers)
        assertEquals(
            localDayRange("2026-03-01", zone).startMillis to localDayRange("2026-04-01", zone).startMillis,
            gateway.readMonths.single(),
        )
        assertEquals(true, viewModel.uiState.value.days.single { it.cell.day == 1 }.hasContext)
        viewModel.nextMonth()
        assertEquals(2, gateway.readMonths.size)
        assertEquals("2026-04-01", gateway.readDays.last())
        assertEquals("2026-04-01" to "2026-05-01", gateway.readMarkers.last())
    }

    @Test
    fun `export writes the selected revision even if another day becomes visible in the picker`() = runTest {
        val viewModel = ReviewViewModel(FakeReviewGateway(emptyList()))
        val revision = revision("选中的上一版")
        viewModel.selectDay(revision.dayKey)
        val suggestedName = requireNotNull(viewModel.beginExport(revision))
        assertTrue(suggestedName.startsWith("DailyM-2026-08-27"))
        assertTrue(suggestedName.endsWith(".md"))
        assertFalse(suggestedName.contains(revision.content.title))
        viewModel.selectDay("2026-08-28")
        assertEquals(null, viewModel.beginExport(revision("另一份回顾")))

        val result = async(start = CoroutineStart.UNDISPATCHED) { viewModel.messages.first() }
        val output = ByteArrayOutputStream()
        viewModel.finishExport { output }

        assertEquals("已另存为 Markdown", result.await())
        val saved = output.toByteArray().toString(Charsets.UTF_8)
        assertTrue(saved.contains("选中的上一版"))
        assertFalse(saved.contains("另一份回顾"))
    }

    @Test
    fun `cancelling or losing the export snapshot cannot save another revision`() = runTest {
        val viewModel = ReviewViewModel(FakeReviewGateway(emptyList()))
        viewModel.beginExport(revision("取消"))
        viewModel.finishExport(null)
        var opened = false
        val result = async(start = CoroutineStart.UNDISPATCHED) { viewModel.messages.first() }
        viewModel.finishExport {
            opened = true
            ByteArrayOutputStream()
        }

        assertEquals("未能恢复选中的回顾，请重新另存", result.await())
        assertFalse(opened)
        assertTrue(viewModel.beginExport(revision("重试")) != null)
    }

    @Test
    fun `picker and write failures show a retry message without exposing private text`() = runTest {
        val viewModel = ReviewViewModel(FakeReviewGateway(emptyList()))
        val revision = revision("私人内容")
        viewModel.beginExport(revision)
        val picker = async(start = CoroutineStart.UNDISPATCHED) { viewModel.messages.first() }
        viewModel.exportPickerFailed()
        assertEquals("无法打开文件选择器，请重试", picker.await())

        assertTrue(viewModel.beginExport(revision) != null)
        val write = async(start = CoroutineStart.UNDISPATCHED) { viewModel.messages.first() }
        viewModel.finishExport { throw IOException("私人内容") }
        assertEquals("文件写入失败，请检查保存位置后重试", write.await())
        assertTrue(viewModel.beginExport(revision) != null)
    }

    private fun revision(title: String) = DailyContextRevision(
        dayKey = "2026-08-27",
        zoneId = "Asia/Hong_Kong",
        content = DailyContextContent(
            title, "摘要", emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
        ),
        generatedAtMillis = hongKongInstant(2026, Calendar.AUGUST, 27),
        providerId = "custom",
        model = "model",
    )

    private fun hongKongInstant(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance(TimeZone.getTimeZone("Asia/Hong_Kong")).apply {
            clear()
            set(year, month, day, 12, 0)
        }.timeInMillis
}

private class MutableReviewTimeProvider(
    var current: ReviewTimeSnapshot,
) : ReviewTimeProvider {
    override fun current(): ReviewTimeSnapshot = current
}

private fun reviewTime(
    year: Int,
    month: Int,
    day: Int,
    hour: Int,
    minute: Int,
    zoneId: String,
): ReviewTimeSnapshot = ReviewTimeSnapshot(
    epochMillis = Calendar.getInstance(TimeZone.getTimeZone(zoneId)).apply {
        clear()
        set(year, month, day, hour, minute)
    }.timeInMillis,
    zoneId = zoneId,
)

private class FakeReviewGateway(
    private val recordings: List<RecordingSummary> = emptyList(),
    private val requestResults: ArrayDeque<DailyContextRequestResult> = ArrayDeque(),
) : ReviewFeatureGateway {
    override val providerSettings = MutableStateFlow(LlmSettings())
    var beforeMonth: suspend () -> Unit = {}
    val readMonths = mutableListOf<Pair<Long, Long>>()
    val readMarkers = mutableListOf<Pair<String, String>>()
    val readDays = mutableListOf<String>()

    override fun dailyContext(dayKey: String): Flow<DailyContext?> {
        readDays += dayKey
        return MutableStateFlow(null)
    }

    override fun contextDays(firstDay: String, endExclusive: String): Flow<List<String>> {
        readMarkers += firstDay to endExclusive
        return MutableStateFlow(listOf(firstDay))
    }

    override fun recordingsByDay(range: LocalDateRange): Flow<Map<String, List<RecordingSummary>>> {
        readMonths += range.startMillis to range.endExclusiveMillis
        return MutableStateFlow(
            recordings.filter { it.recordedAtMillis in range.startMillis until range.endExclusiveMillis }
                .sortedByDescending { it.recordedAtMillis }
                .groupBy { dayKeyAt(it.recordedAtMillis, range.zone.id) },
        ).onStart { beforeMonth() }
    }

    val requests = mutableListOf<Triple<String, String, DailyContextApproval>>()

    override suspend fun previousDailyContext(dayKey: String) = null

    val cancelRequests = mutableListOf<Pair<String, String>>()

    override suspend fun cancelWaiting(dayKey: String, requestId: String): Boolean {
        cancelRequests += dayKey to requestId
        return true
    }

    override suspend fun requestDailyContext(
        dayKey: String,
        zoneId: String,
        approval: DailyContextApproval,
    ): DailyContextRequestResult {
        requests += Triple(dayKey, zoneId, approval)
        return requestResults.removeFirstOrNull() ?: DailyContextRequestResult.QUEUED
    }
}
