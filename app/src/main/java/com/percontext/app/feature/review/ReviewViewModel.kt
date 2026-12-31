package com.percontext.app.feature.review

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.percontext.app.domain.dailycontext.DailyContext
import com.percontext.app.domain.dailycontext.DailyContextApproval
import com.percontext.app.domain.dailycontext.DailyContextRequestResult
import com.percontext.app.domain.dailycontext.DailyContextRequestResult.ConfirmationRequired
import com.percontext.app.domain.dailycontext.DailyContextRevision
import com.percontext.app.domain.dailycontext.DailyContextScope
import com.percontext.app.domain.dailycontext.DailyContextSelection
import com.percontext.app.domain.dailycontext.DailyContextStatus
import com.percontext.app.domain.dailycontext.LocalDateRange
import com.percontext.app.domain.dailycontext.dayKeyAt
import com.percontext.app.domain.llm.LlmProviderPresets
import com.percontext.app.domain.llm.LlmSettings
import com.percontext.app.domain.model.RecordingSummary
import com.percontext.app.domain.model.TranscriptStatus
import java.io.OutputStream
import java.time.LocalDate
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ReviewCalendarDay(
    val cell: CalendarDayCell,
    val recordingCount: Int,
    val hasContext: Boolean,
)

data class ReviewUiState(
    val month: CalendarMonth,
    val days: List<ReviewCalendarDay>,
    val selectedDayKey: String,
    val selectedRecordings: List<RecordingSummary>,
    val selectedContext: DailyContext?,
    val providerSettings: LlmSettings = LlmSettings(),
    val todayDayKey: String,
    val zoneId: String,
) {
    val selection = DailyContextSelection(
        recordIds = selectedRecordings.asSequence()
            .filter { it.transcriptStatus == TranscriptStatus.SUCCEEDED }
            .map { it.recordId }
            .toSet(),
        settings = providerSettings,
    )
    val selectedTranscriptCount: Int get() = selection.recordIds.size
    val providerName: String?
        get() {
            val provider = LlmProviderPresets.find(providerSettings.providerId)
            return when {
                !providerSettings.hasApiKey || provider == null -> null
                provider == LlmProviderPresets.custom -> "自定义服务"
                else -> provider.displayName
            }
        }
}

data class ReviewTimeSnapshot(
    val epochMillis: Long,
    val zoneId: String,
)

fun interface ReviewTimeProvider {
    fun current(): ReviewTimeSnapshot
}

private object SystemReviewTimeProvider : ReviewTimeProvider {
    override fun current(): ReviewTimeSnapshot = ReviewTimeSnapshot(
        epochMillis = System.currentTimeMillis(),
        zoneId = TimeZone.getDefault().id,
    )
}

private data class ReviewCalendarState(
    val month: CalendarMonth,
    val selectedDayKey: String,
    val todayDayKey: String,
    val zoneId: String,
)

class ReviewViewModel(
    private val gateway: ReviewFeatureGateway,
    private val timeProvider: ReviewTimeProvider = SystemReviewTimeProvider,
) : ViewModel() {
    private val initialTime = timeProvider.current()
    private val initialTodayDayKey = initialTime.dayKey()
    private val calendarState = MutableStateFlow(
        ReviewCalendarState(
            month = CalendarMonth.at(initialTime.epochMillis, initialTime.zoneId),
            selectedDayKey = initialTodayDayKey,
            todayDayKey = initialTodayDayKey,
            zoneId = initialTime.zoneId,
        ),
    )
    private val mutableMessages = MutableSharedFlow<String>(extraBufferCapacity = 1)
    private var pendingExport: DailyContextRevision? = null
    private val mutableRegenerationConfirmation = MutableStateFlow<ConfirmationRequired?>(null)

    val messages: Flow<String> = mutableMessages
    val regenerationConfirmation: StateFlow<ConfirmationRequired?> =
        mutableRegenerationConfirmation.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<ReviewUiState> = calendarState
        .map { it.month to it.zoneId }
        .distinctUntilChanged()
        .flatMapLatest { (month, zoneId) ->
            val first = month.firstDayKey()
            val end = month.shifted(1).firstDayKey()
            val range = LocalDateRange(LocalDate.parse(first), LocalDate.parse(end), zoneId)
            val recordings = gateway.recordingsByDay(range)
            val cells = month.cells()
            val overview = combine(recordings, gateway.contextDays(first, end).distinctUntilChanged()) { byDay, days ->
                cells.map { cell ->
                    ReviewCalendarDay(
                        cell = cell,
                        recordingCount = byDay[cell.dayKey].orEmpty().size,
                        hasContext = cell.dayKey in days,
                    )
                } to byDay
            }
            val selection = calendarState
                .filter { it.month == month && it.zoneId == zoneId }
                .flatMapLatest { calendar ->
                    gateway.dailyContext(calendar.selectedDayKey).map { calendar to it }
                }
            combine(overview, selection) { (days, byDay), (calendar, context) ->
                val selected = byDay[calendar.selectedDayKey].orEmpty()
                ReviewUiState(
                    month = month,
                    days = days,
                    selectedDayKey = calendar.selectedDayKey,
                    selectedRecordings = selected,
                    selectedContext = context,
                    todayDayKey = calendar.todayDayKey,
                    zoneId = zoneId,
                )
            }
        }
        .combine(gateway.providerSettings) { state, settings ->
            state.copy(providerSettings = settings)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = ReviewUiState(
                month = calendarState.value.month,
                days = calendarState.value.month.cells().map { ReviewCalendarDay(it, 0, false) },
                selectedDayKey = calendarState.value.selectedDayKey,
                selectedRecordings = emptyList(),
                selectedContext = null,
                todayDayKey = calendarState.value.todayDayKey,
                zoneId = calendarState.value.zoneId,
            ),
        )

    fun onScreenResumed() {
        refreshCurrentTime(alignVisibleDay = true)
    }

    fun previousMonth() = changeMonth(-1)

    fun nextMonth() = changeMonth(1)

    fun selectDay(dayKey: String) {
        val current = calendarState.value
        if (dayKey !in current.month) return
        calendarState.value = current.copy(selectedDayKey = dayKey)
        mutableRegenerationConfirmation.value = null
    }

    suspend fun previousDailyContext(dayKey: String): DailyContextRevision? = try {
        gateway.previousDailyContext(dayKey)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        mutableMessages.emit("无法读取上一版回顾，请重新打开详情")
        null
    }

    internal fun beginExport(revision: DailyContextRevision): String? {
        if (pendingExport != null) return null
        pendingExport = revision
        return revision.fileName()
    }

    internal fun exportPickerFailed() {
        pendingExport = null
        mutableMessages.tryEmit("无法打开文件选择器，请重试")
    }

    internal fun finishExport(openOutput: (() -> OutputStream?)?) {
        val revision = pendingExport
        pendingExport = null
        if (openOutput == null) return
        if (revision == null) {
            mutableMessages.tryEmit("未能恢复选中的回顾，请重新另存")
            return
        }
        viewModelScope.launch {
            try {
                revision.writeMarkdown(openOutput)
                mutableMessages.emit("已另存为 Markdown")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                mutableMessages.emit("文件写入失败，请检查保存位置后重试")
            }
        }
    }

    fun requestDailyContext(visible: ReviewUiState) {
        val current = calendarState.value
        if (visible.selectedDayKey != current.selectedDayKey || visible.zoneId != current.zoneId) return
        enqueueDailyContext(visible.selectedDayKey, visible.zoneId, visible.selection)
    }

    fun cancelWaiting(context: DailyContext?) {
        val requestId = context?.requestId ?: return
        if (context.status != DailyContextStatus.QUEUED || context.dayKey != calendarState.value.selectedDayKey) return
        viewModelScope.launch {
            val message = try {
                if (gateway.cancelWaiting(context.dayKey, requestId)) "已取消等待，本次未发送"
                else "任务已开始或结束，无法取消等待"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                "无法确认是否已取消，请查看任务状态"
            }
            mutableMessages.emit(message)
        }
    }

    fun confirmRegeneration(scope: DailyContextScope) {
        if (mutableRegenerationConfirmation.value?.scope != scope) return
        mutableRegenerationConfirmation.value = null
        enqueueDailyContext(scope.dayKey, scope.zoneId, scope)
    }

    fun dismissRegenerationConfirmation() {
        mutableRegenerationConfirmation.value = null
    }

    private fun enqueueDailyContext(
        dayKey: String,
        zoneId: String,
        approval: DailyContextApproval,
    ) {
        viewModelScope.launch {
            try {
                when (val result = gateway.requestDailyContext(dayKey, zoneId, approval)) {
                    DailyContextRequestResult.QUEUED -> Unit
                    is ConfirmationRequired -> {
                        val current = calendarState.value
                        if (current.selectedDayKey == dayKey && current.zoneId == zoneId) {
                            mutableRegenerationConfirmation.value = result
                        }
                    }
                    DailyContextRequestResult.NO_TRANSCRIPTS ->
                        mutableMessages.emit("这一天还没有可整理的转写")
                    DailyContextRequestResult.MISSING_API_KEY ->
                        mutableMessages.emit("请先在设置中保存模型服务 API Key")
                    DailyContextRequestResult.ALREADY_RUNNING ->
                        mutableMessages.emit("这一天正在生成回顾")
                    DailyContextRequestResult.ENQUEUE_FAILED ->
                        mutableMessages.emit("未能启动回顾任务，请稍后重试")
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                mutableMessages.emit("未能启动回顾任务，请稍后重试")
            }
        }
    }

    private fun changeMonth(delta: Int) {
        val currentTime = refreshCurrentTime(alignVisibleDay = false)
        val current = calendarState.value
        val changed = current.month.shifted(delta)
        val currentMonth = CalendarMonth.at(currentTime.epochMillis, currentTime.zoneId)
        calendarState.value = current.copy(
            month = changed,
            selectedDayKey = if (changed == currentMonth) {
                currentTime.dayKey()
            } else {
                changed.firstDayKey()
            },
        )
        mutableRegenerationConfirmation.value = null
    }

    private fun refreshCurrentTime(alignVisibleDay: Boolean): ReviewTimeSnapshot {
        val currentTime = timeProvider.current()
        val current = calendarState.value
        val currentTodayDayKey = currentTime.dayKey()
        val changed = current.todayDayKey != currentTodayDayKey ||
            current.zoneId != currentTime.zoneId
        if (changed) {
            calendarState.value = current.copy(
                month = if (alignVisibleDay) {
                    CalendarMonth.at(currentTime.epochMillis, currentTime.zoneId)
                } else {
                    current.month
                },
                selectedDayKey = if (alignVisibleDay) currentTodayDayKey else current.selectedDayKey,
                todayDayKey = currentTodayDayKey,
                zoneId = currentTime.zoneId,
            )
            mutableRegenerationConfirmation.value = null
        }
        return currentTime
    }
}

private fun ReviewTimeSnapshot.dayKey(): String = dayKeyAt(epochMillis, zoneId)
