package com.percontext.app.feature.record

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.percontext.app.core.util.formatDuration
import com.percontext.app.core.util.formatRecordDate
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.ui.component.DailyPageScaffold
import com.percontext.app.domain.recording.RecordingSession
import com.percontext.app.ui.theme.HairlineColor
import com.percontext.app.ui.theme.InkColor
import com.percontext.app.ui.theme.LocalColor
import com.percontext.app.ui.theme.PerContextTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val timelineDate = DateTimeFormatter.ofPattern("yyyy年M月d日", Locale.CHINA)
private val timelineTime = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.CHINA)

@Composable
fun RecordRoute(
    viewModel: RecordViewModel,
    onStartRecording: () -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var pendingDelete by remember { mutableStateOf<VoiceRecord?>(null) }
    var copyId by rememberSaveable { mutableStateOf<String?>(null) }
    val copyPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mp4")) { uri ->
        viewModel.saveRecordingCopy(copyId, uri?.toString())
        copyId = null
    }

    LaunchedEffect(viewModel) {
        viewModel.messages.collect(snackbarHostState::showSnackbar)
    }

    RecordScreen(
        state = state,
        snackbarHostState = snackbarHostState,
        onStartRecording = onStartRecording,
        onStopRecording = viewModel::stopRecording,
        onRetrySave = viewModel::retryRecordingSave,
        onSaveCopy = { recordId ->
            if (copyId == null) {
                copyId = recordId
                try {
                    copyPicker.launch("DailyM录音.m4a")
                } catch (_: Exception) {
                    copyId = null
                    viewModel.copyPickerFailed()
                }
            }
        },
        onTogglePlayback = viewModel::togglePlayback,
        onSeekPlayback = viewModel::seekPlayback,
        onRequestTranscription = viewModel::requestTranscription,
        onCancelTranscription = viewModel::cancelTranscription,
        onRequestDelete = { pendingDelete = it },
        onLoadMore = viewModel::loadMore,
        loadAudioSize = viewModel::audioSize,
        loadTranscript = viewModel::transcriptText,
        onOpenSettings = onOpenSettings,
    )

    pendingDelete?.let { record ->
        DeleteRecordingDialog(
            record = record,
            onConfirm = {
                viewModel.delete(record)
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null },
        )
    }
}

@Composable
fun RecordScreen(
    state: RecordUiState,
    snackbarHostState: SnackbarHostState,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onTogglePlayback: (VoiceRecord) -> Unit,
    onSeekPlayback: (String, Float) -> Unit,
    onRequestTranscription: (VoiceRecord) -> Unit,
    onRequestDelete: (VoiceRecord) -> Unit,
    onLoadMore: () -> Unit = {},
    loadAudioSize: suspend (VoiceRecord) -> Long? = { null },
    loadTranscript: suspend (String) -> String? = { null },
    onOpenSettings: () -> Unit = {},
    onRetrySave: (String) -> Unit = {},
    onSaveCopy: (String) -> Unit = {},
    onCancelTranscription: (String) -> Unit = {},
) {
    val recordsListState = rememberLazyListState()
    val zone = ZoneId.systemDefault()
    val recordsByDay = remember(state.records, zone) {
        state.records.groupBy { Instant.ofEpochMilli(it.createdAtMillis).atZone(zone).toLocalDate() }
    }
    val firstRecordId = state.records.firstOrNull()?.id
    var previousFirstRecordId by remember { mutableStateOf(firstRecordId) }
    var previousRecordCount by remember { mutableIntStateOf(state.totalCount) }
    var openedTranscript by remember { mutableStateOf<VoiceRecord?>(null) }

    val firstPendingId = state.pendingSaves.firstOrNull()?.recordId
    var previousPendingId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(firstPendingId) {
        if (firstPendingId != null && firstPendingId != previousPendingId &&
            (previousPendingId == null || state.pendingSaves.any { it.recordId == previousPendingId })
        ) {
            recordsListState.scrollToItem(0)
        }
        previousPendingId = firstPendingId
    }

    LaunchedEffect(firstRecordId, state.totalCount) {
        val newRecordInserted = previousFirstRecordId != null &&
            firstRecordId != previousFirstRecordId &&
            state.totalCount > previousRecordCount
        if (newRecordInserted) recordsListState.scrollToItem(0)

        previousFirstRecordId = firstRecordId
        previousRecordCount = state.totalCount
    }

    DailyPageScaffold(
        snackbarHostState = snackbarHostState,
        onOpenSettings = onOpenSettings,
        animatePerch = state.recordingSession !is RecordingSession.Recording,
        panel = { metrics ->
            RecordingHero(
                session = state.recordingSession,
                inputLevel = state.recordingInputLevel,
                panelHeight = metrics.panelHeight,
                onStartRecording = onStartRecording,
                onStopRecording = onStopRecording,
                modifier = Modifier.fillMaxWidth().heightIn(min = metrics.panelHeight)
                    .testTag("recording_controls"),
            )
        },
        details = { modifier ->
            LazyColumn(
                state = recordsListState,
                modifier = modifier.testTag("recent_records_list"),
                contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "recent_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "最近记录",
                            style = MaterialTheme.typography.titleLarge,
                            color = InkColor,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "${state.totalCount} 条",
                            color = LocalColor,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                items(state.pendingSaves, key = { "pending_${it.recordId}" }) { save ->
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            "录音待保存 · ${formatDuration(save.durationMillis)}",
                            style = MaterialTheme.typography.titleMedium,
                            color = InkColor,
                        )
                        Text(
                            formatRecordDate(save.startedAtMillis),
                            style = MaterialTheme.typography.bodyMedium,
                            color = LocalColor,
                        )
                        if (save.audioLocation.startsWith("content://")) {
                            Text(
                                "系统可能清理未发布的录音，请尽快重试或另存。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = LocalColor,
                            )
                        }
                        Row {
                            TextButton(onClick = { onRetrySave(save.recordId) }) { Text("重试保存") }
                            TextButton(onClick = { onSaveCopy(save.recordId) }) { Text("另存一份") }
                        }
                    }
                }
                if (state.records.isEmpty() && state.pendingSaves.isEmpty()) {
                    item(key = "empty_timeline") { EmptyTimeline() }
                } else {
                    recordsByDay.forEach { (day, records) ->
                        item(key = "day_$day") {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = day.format(timelineDate),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = LocalColor,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                HorizontalDivider(Modifier.weight(1f), color = HairlineColor)
                            }
                        }
                        items(records, key = VoiceRecord::id) { record ->
                            RecordingCard(
                                record = record,
                                time = Instant.ofEpochMilli(record.createdAtMillis).atZone(zone).format(timelineTime),
                                playback = state.playback,
                                loadAudioSize = loadAudioSize,
                                onTogglePlayback = { onTogglePlayback(record) },
                                onSeekPlayback = { onSeekPlayback(record.id, it) },
                                onRequestTranscription = { onRequestTranscription(record) },
                                onCancelTranscription = { onCancelTranscription(record.id) },
                                onRequestDelete = { onRequestDelete(record) },
                                onOpenTranscript = { openedTranscript = record },
                            )
                        }
                    }
                    if (state.records.size < state.totalCount) {
                        item(key = "more_records") {
                            LaunchedEffect(state.records.size) { onLoadMore() }
                            Text("正在加载更早的记录…", color = LocalColor)
                        }
                    }
                }
            }
        },
    )

    openedTranscript?.let { record ->
        TranscriptDialog(
            recordId = record.id,
            createdAtMillis = record.createdAtMillis,
            loadTranscript = loadTranscript,
            onDismiss = { openedTranscript = null },
        )
    }
}

@Preview(showBackground = true, widthDp = 390, heightDp = 844)
@Composable
private fun RecordScreenPreview() {
    PerContextTheme {
        RecordScreen(
            state = RecordUiState(
                records = listOf(
                    VoiceRecord(
                        id = "record_preview",
                        createdAtMillis = 1_788_000_000_000L,
                        durationMillis = 127_000L,
                        audioLocation = "/recordings/record_preview.m4a",
                        audioCodec = "AAC-LC/M4A",
                        status = RecordStatus.RECORDED,
                    ),
                ),
            ),
            snackbarHostState = remember { SnackbarHostState() },
            onStartRecording = {},
            onStopRecording = {},
            onTogglePlayback = {},
            onSeekPlayback = { _, _ -> },
            onRequestTranscription = {},
            onRequestDelete = {},
            onOpenSettings = {},
        )
    }
}
