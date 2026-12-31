package com.percontext.app.feature.review

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.percontext.app.domain.dailycontext.DailyContext
import com.percontext.app.domain.dailycontext.DailyContextFailureCode
import com.percontext.app.domain.dailycontext.DailyContextRequestResult.ConfirmationRequired
import com.percontext.app.domain.dailycontext.DailyContextRevision
import com.percontext.app.domain.dailycontext.DailyContextScope
import com.percontext.app.domain.dailycontext.DailyContextStatus
import com.percontext.app.domain.dailycontext.revision
import com.percontext.app.feature.record.RecordViewModel
import com.percontext.app.ui.component.CalendarDayLayout
import com.percontext.app.ui.component.DailyPageScaffold
import com.percontext.app.ui.component.DailyPanelMetrics
import com.percontext.app.ui.theme.HairlineColor
import com.percontext.app.ui.theme.InkColor
import com.percontext.app.ui.theme.LocalColor
import com.percontext.app.ui.theme.MutedColor
import com.percontext.app.ui.theme.PerContextTheme
import com.percontext.app.ui.theme.RecordColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun ReviewRoute(
    viewModel: ReviewViewModel,
    recordViewModel: RecordViewModel,
    onOpenSettings: () -> Unit,
    onOpenRecorder: () -> Unit,
) {
    val recordingActions = remember(recordViewModel) {
        DayRecordingActions(
            playback = recordViewModel.playback,
            messages = recordViewModel.messages,
            toggle = recordViewModel::toggleDayPlayback,
            stop = recordViewModel::stopPlayback,
            seek = recordViewModel::seekPlayback,
            transcribe = recordViewModel::requestTranscription,
            cancel = recordViewModel::cancelTranscription,
            transcript = recordViewModel::transcriptText,
        )
    }
    val state = viewModel.uiState.collectAsStateWithLifecycle().value
    val regenerationConfirmation by
        viewModel.regenerationConfirmation.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.applicationContext.contentResolver
    val documentPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        if (uri == null) viewModel.finishExport(null)
        else viewModel.finishExport { resolver.openOutputStream(uri, "wt") }
    }

    LaunchedEffect(viewModel) {
        viewModel.messages.collect(snackbarHostState::showSnackbar)
    }
    LifecycleResumeEffect(viewModel) {
        viewModel.onScreenResumed()
        onPauseOrDispose { }
    }

    ReviewScreen(
        state = state,
        snackbarHostState = snackbarHostState,
        onPreviousMonth = viewModel::previousMonth,
        onNextMonth = viewModel::nextMonth,
        onSelectDay = viewModel::selectDay,
        onRequestDailyContext = { viewModel.requestDailyContext(state) },
        onCancelWaiting = { viewModel.cancelWaiting(state.selectedContext) },
        recordingActions = recordingActions,
        onOpenRecorder = onOpenRecorder,
        onOpenSettings = onOpenSettings,
        regenerationConfirmation = regenerationConfirmation,
        onConfirmRegeneration = viewModel::confirmRegeneration,
        onDismissRegenerationConfirmation = viewModel::dismissRegenerationConfirmation,
        previousDailyContext = viewModel::previousDailyContext,
        onCopy = { revision ->
            scope.launch {
                val message = try {
                    val clip = ClipData.newPlainText("当天回顾", revision.exportText(markdown = false))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        clip.description.extras = PersistableBundle().apply {
                            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                        }
                    }
                    clipboard.setClipEntry(ClipEntry(clip))
                    "已复制完整回顾"
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    "复制失败，请尝试另存为 Markdown"
                }
                snackbarHostState.showSnackbar(message)
            }
        },
        onSaveMarkdown = { revision ->
            viewModel.beginExport(revision)?.let { fileName ->
                try {
                    documentPicker.launch(fileName)
                } catch (_: Exception) {
                    viewModel.exportPickerFailed()
                }
            }
        },
    )
}

@Composable
internal fun ReviewScreen(
    state: ReviewUiState,
    snackbarHostState: SnackbarHostState,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onSelectDay: (String) -> Unit,
    onRequestDailyContext: () -> Unit,
    onOpenSettings: () -> Unit,
    recordingActions: DayRecordingActions = DayRecordingActions(),
    onOpenRecorder: () -> Unit = {},
    onCancelWaiting: () -> Unit = {},
    regenerationConfirmation: ConfirmationRequired? = null,
    onConfirmRegeneration: (DailyContextScope) -> Unit = {},
    onDismissRegenerationConfirmation: () -> Unit = {},
    previousDailyContext: suspend (String) -> DailyContextRevision? = { null },
    onCopy: (DailyContextRevision) -> Unit = {},
    onSaveMarkdown: (DailyContextRevision) -> Unit = {},
) {
    var recordingsOpen by remember(state.selectedDayKey) { mutableStateOf(false) }
    var contextOpen by remember(state.selectedDayKey) { mutableStateOf(false) }

    val current = if (contextOpen) state.selectedContext?.revision() else null
    val detailsListState = rememberLazyListState()
    DailyPageScaffold(
        snackbarHostState = if (current == null) snackbarHostState else remember { SnackbarHostState() },
        onOpenSettings = onOpenSettings,
        panel = { metrics ->
            CalendarPanel(
                state = state,
                metrics = metrics,
                onPreviousMonth = onPreviousMonth,
                onNextMonth = onNextMonth,
                onSelectDay = onSelectDay,
            )
        },
        details = { modifier ->
            LazyColumn(
                modifier = modifier.testTag("review_details_list"),
                state = detailsListState,
                contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
            ) {
                item(key = "selected_day_details") {
                    SelectedDaySection(
                        state = state,
                        onOpenSettings = onOpenSettings,
                        onOpenRecorder = onOpenRecorder,
                        onOpenRecordings = { recordingsOpen = true },
                        onOpenContext = { contextOpen = true },
                        onRequestDailyContext = onRequestDailyContext,
                        onCancelWaiting = onCancelWaiting,
                    )
                }
            }
        },
    )

    if (recordingsOpen) {
        DayRecordingListDialog(
            dayKey = state.selectedDayKey,
            recordings = state.selectedRecordings,
            zoneId = state.zoneId,
            actions = recordingActions,
            onDismiss = { recordingsOpen = false },
        )
    }
    if (current != null) {
        var previous by remember(current) { mutableStateOf<DailyContextRevision?>(null) }
        LaunchedEffect(current) {
            previous = previousDailyContext(current.dayKey)
        }
        DailyContextDialog(
            current = current,
            previous = previous,
            snackbarHostState = snackbarHostState,
            onCopy = onCopy,
            onSaveMarkdown = onSaveMarkdown,
            onDismiss = { contextOpen = false },
        )
    }
    if (regenerationConfirmation?.scope?.dayKey == state.selectedDayKey &&
        regenerationConfirmation.scope.zoneId == state.zoneId
    ) {
        RegenerationConfirmationDialog(
            confirmation = regenerationConfirmation,
            replacing = state.selectedContext?.content != null,
            onConfirm = { onConfirmRegeneration(regenerationConfirmation.scope) },
            onDismiss = onDismissRegenerationConfirmation,
        )
    }
}

@Composable
private fun CalendarPanel(
    state: ReviewUiState,
    metrics: DailyPanelMetrics,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onSelectDay: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().heightIn(min = metrics.contentHeight)
            .padding(horizontal = 14.dp, vertical = 10.dp).testTag("review_calendar"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(metrics.monthHeaderHeight),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onPreviousMonth,
                modifier = Modifier.width(48.dp).height(metrics.monthHeaderHeight)
                    .testTag("previous_month").semantics { contentDescription = "上个月" },
                contentPadding = PaddingValues(0.dp),
            ) {
                Text("‹", fontSize = 28.sp, lineHeight = 32.sp, color = PerContextTheme.colors.heroMuted)
            }
            Text(
                text = state.month.title,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
                color = PerContextTheme.colors.heroInk,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(
                onClick = onNextMonth,
                modifier = Modifier.width(48.dp).height(metrics.monthHeaderHeight)
                    .testTag("next_month").semantics { contentDescription = "下个月" },
                contentPadding = PaddingValues(0.dp),
            ) {
                Text("›", fontSize = 28.sp, lineHeight = 32.sp, color = PerContextTheme.colors.heroMuted)
            }
        }
        Row(modifier = Modifier.fillMaxWidth().height(metrics.weekdayHeight)) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEach { weekday ->
                Text(
                    text = weekday,
                    modifier = Modifier.weight(1f),
                    color = PerContextTheme.colors.heroMuted,
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        state.days.chunked(7).forEach { week ->
            Row(modifier = Modifier.fillMaxWidth()) {
                week.forEach { day ->
                    CalendarDay(
                        day = day,
                        selected = day.cell.dayKey == state.selectedDayKey,
                        today = day.cell.dayKey == state.todayDayKey,
                        onSelect = { day.cell.dayKey?.let(onSelectDay) },
                        modifier = Modifier.weight(1f).height(metrics.dayHeight),
                    )
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Row(
            modifier = Modifier.height(metrics.legendHeight).padding(horizontal = 8.dp).testTag("calendar_legend"),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CalendarLegend(LocalColor, "已有回顾")
            CalendarLegend(RecordColor, "有录音")
        }
    }
}

@Composable
private fun CalendarDay(
    day: ReviewCalendarDay,
    selected: Boolean,
    today: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dayNumber = day.cell.day
    Box(
        modifier = modifier
            .padding(CalendarDayLayout.padding)
            .clip(RoundedCornerShape(13.dp))
            .then(
                if (selected) Modifier.background(PerContextTheme.colors.heroInk)
                else if (today) Modifier.border(1.dp, HairlineColor, RoundedCornerShape(13.dp))
                else Modifier,
            )
            .then(
                if (dayNumber != null) {
                    Modifier
                        .clickable(onClick = onSelect)
                        .semantics { this.selected = selected }
                        .testTag("review_day_${day.cell.dayKey}")
                } else Modifier,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (dayNumber != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = dayNumber.toString(),
                    modifier = Modifier.testTag("review_day_text_${day.cell.dayKey}"),
                    color = if (selected) PerContextTheme.colors.hero else PerContextTheme.colors.heroInk,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected || today) FontWeight.SemiBold else FontWeight.Normal,
                )
                Spacer(Modifier.height(CalendarDayLayout.markerGap))
                Box(
                    modifier = Modifier
                        .size(CalendarDayLayout.markerSize)
                        .testTag("review_day_marker_${day.cell.dayKey}")
                        .then(
                            if (selected && (day.hasContext || day.recordingCount > 0)) {
                                Modifier.border(1.dp, PerContextTheme.colors.hero, CircleShape)
                            } else {
                                Modifier
                            },
                        )
                        .background(
                            color = when {
                                day.hasContext -> LocalColor
                                day.recordingCount > 0 -> RecordColor
                                else -> Color.Transparent
                            },
                            shape = CircleShape,
                        ),
                )
            }
        }
    }
}

@Composable
private fun CalendarLegend(color: Color, label: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Text(label, color = PerContextTheme.colors.heroMuted, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun SelectedDaySection(
    state: ReviewUiState,
    onOpenSettings: () -> Unit,
    onOpenRecorder: () -> Unit,
    onOpenRecordings: () -> Unit,
    onOpenContext: () -> Unit,
    onRequestDailyContext: () -> Unit,
    onCancelWaiting: () -> Unit,
) {
    val context = state.selectedContext
    val count = state.selectedRecordings.size
    val available = state.selectedTranscriptCount
    val today = state.selectedDayKey == state.todayDayKey
    val anyRunning = state.selectedRecordings.any { it.transcriptStatus.isActive }
    val (nextStep, onAction) = when {
        available > 0 && state.providerName == null -> "设置模型服务" to onOpenSettings
        available > 0 -> null to onRequestDailyContext
        anyRunning -> "查看转写进度" to onOpenRecordings
        count > 0 -> "选择录音转写" to onOpenRecordings
        today -> "去记录" to onOpenRecorder
        else -> "这一天没有录音" to null
    }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                text = "回顾",
                color = MutedColor,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.testTag("review_section_label"),
            )
            if (available > 0) {
                Text(
                    text = state.providerName?.let { "模型服务 · $it" } ?: "未设置模型服务",
                    color = MutedColor,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onOpenRecordings)
                .testTag("selected_day_recordings")
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.selectedDayKey.toChineseDate(),
                    modifier = Modifier.testTag("selected_day_date"),
                    color = InkColor,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = when {
                        available > 0 && state.providerName != null && context?.status?.isActive != true ->
                            "$count 段录音 · 生成时发送 $available 条转写"
                        available > 0 -> "$count 段录音 · $available 条转写可用"
                        count > 0 -> "$count 段录音 · 暂无可用转写"
                        else -> "0 段录音"
                    },
                    color = MutedColor,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Text(
                text = "›",
                color = MutedColor,
                fontSize = 28.sp,
            )
        }
        Spacer(Modifier.height(4.dp))
        HorizontalDivider(color = HairlineColor)
        Spacer(Modifier.height(6.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            when {
                context?.content != null -> DailyContextPreview(
                    context = context,
                    onOpen = onOpenContext,
                    onRefresh = onAction,
                    nextStep = nextStep,
                    onCancelWaiting = onCancelWaiting,
                )
                context?.status?.isActive == true -> GenerationProgress(context, onCancelWaiting)
                onAction == null -> Text("这一天没有录音", color = MutedColor)
                else -> GenerateContent(
                    context = context,
                    nextStep = nextStep,
                    onAction = onAction,
                )
            }
        }
    }
}

@Composable
internal fun GenerationProgress(context: DailyContext, onCancelWaiting: () -> Unit) {
    val waiting = context.status == DailyContextStatus.QUEUED
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!waiting) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(
            text = when {
                waiting -> "等待发送"
                context.content != null -> "正在刷新…"
                else -> "生成中…"
            },
            color = MutedColor,
        )
        if (waiting && context.requestId != null) {
            TextButton(onClick = onCancelWaiting) { Text("取消等待") }
        }
    }
}

@Composable
private fun GenerateContent(
    context: DailyContext?,
    nextStep: String?,
    onAction: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val cancelled = context?.failureCode == DailyContextFailureCode.CANCELLED
        val failed = context?.status == DailyContextStatus.FAILED && !cancelled
        if (failed) {
            Text(
                text = context?.failureCode?.confirmationMessage() ?: "生成失败",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(12.dp))
        }
        Button(onClick = onAction, modifier = Modifier.fillMaxWidth()) {
            Text(
                when {
                    nextStep != null -> nextStep
                    context?.failureCode?.requiresConfirmation == true -> "重新确认发送范围"
                    failed -> "重新生成"
                    else -> "生成回顾"
                },
            )
        }
    }
}

internal fun String.toChineseDate(): String {
    val parts = split('-')
    return if (parts.size == 3) {
        "${parts[0]} 年 ${parts[1].toIntOrNull() ?: parts[1]} 月 " +
            "${parts[2].toIntOrNull() ?: parts[2]} 日"
    } else {
        this
    }
}
