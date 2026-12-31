package com.percontext.app.feature.review

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.percontext.app.R
import com.percontext.app.core.media.PlaybackState
import com.percontext.app.core.util.formatDuration
import com.percontext.app.domain.model.RecordingSummary
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.feature.record.TranscriptDialog
import com.percontext.app.ui.theme.HairlineColor
import com.percontext.app.ui.theme.InkColor
import com.percontext.app.ui.theme.LocalColor
import com.percontext.app.ui.theme.MutedColor
import com.percontext.app.ui.theme.RecordColor
import com.percontext.app.ui.theme.SurfaceColor
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

internal class DayRecordingActions(
    val playback: StateFlow<PlaybackState> = MutableStateFlow(PlaybackState()),
    val messages: Flow<String> = emptyFlow(),
    val toggle: suspend (String) -> Unit = {},
    val stop: (String) -> Unit = {},
    val seek: (String, Float) -> Unit = { _, _ -> },
    val transcribe: (String, TranscriptStatus) -> Unit = { _, _ -> },
    val cancel: (String) -> Unit = {},
    val transcript: suspend (String) -> String? = { null },
)

@Composable
internal fun DayRecordingListDialog(
    dayKey: String,
    recordings: List<RecordingSummary>,
    zoneId: String,
    actions: DayRecordingActions,
    onDismiss: () -> Unit,
) {
    val playback by actions.playback.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val messages = remember { SnackbarHostState() }
    var openedTranscript by remember { mutableStateOf<RecordingSummary?>(null) }
    var lastPlayed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(actions) {
        actions.messages.collect(messages::showSnackbar)
    }
    DisposableEffect(actions) {
        onDispose { lastPlayed?.let(actions.stop) }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .testTag("day_recordings_backdrop")
                .pointerInput(onDismiss) {
                    detectTapGestures(onTap = { onDismiss() })
                }
                .padding(horizontal = 24.dp, vertical = 48.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 520.dp)
                    .heightIn(min = 220.dp, max = 580.dp)
                    .pointerInput(Unit) { detectTapGestures(onTap = {}) }
                    .testTag("day_recordings_dialog"),
                shape = RoundedCornerShape(26.dp),
                color = SurfaceColor,
                tonalElevation = 6.dp,
                shadowElevation = 18.dp,
            ) {
                Column(
                    modifier = Modifier.padding(
                        start = 22.dp,
                        top = 18.dp,
                        end = 14.dp,
                        bottom = 22.dp,
                    ),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = dayKey.toChineseDate(),
                                color = InkColor,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "${recordings.size} 段录音",
                                color = MutedColor,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭当天录音",
                                tint = MutedColor,
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = HairlineColor)
                    if (recordings.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("当天没有录音", color = MutedColor)
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .testTag("day_recordings_list"),
                        ) {
                            items(recordings, key = RecordingSummary::recordId) { recording ->
                                val id = recording.recordId
                                DayRecordingRow(
                                    recording = recording,
                                    zoneId = zoneId,
                                    playback = playback.takeIf { it.recordId == id },
                                    onPlay = {
                                        lastPlayed = id
                                        scope.launch { actions.toggle(id) }
                                    },
                                    onSeek = { actions.seek(id, it) },
                                    onAction = {
                                        when (recording.transcriptStatus) {
                                            TranscriptStatus.SUCCEEDED -> openedTranscript = recording
                                            TranscriptStatus.QUEUED, TranscriptStatus.PROCESSING -> actions.cancel(id)
                                            else -> actions.transcribe(id, recording.transcriptStatus)
                                        }
                                    },
                                )
                                HorizontalDivider(color = HairlineColor)
                            }
                        }
                    }
                }
            }
            SnackbarHost(messages, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
    openedTranscript?.let { item ->
        TranscriptDialog(
            recordId = item.recordId,
            createdAtMillis = item.recordedAtMillis,
            loadTranscript = actions.transcript,
            onDismiss = { openedTranscript = null },
        )
    }
}

@Composable
private fun DayRecordingRow(
    recording: RecordingSummary,
    zoneId: String,
    playback: PlaybackState?,
    onPlay: () -> Unit,
    onSeek: (Float) -> Unit,
    onAction: () -> Unit,
) {
    val (status, action) = when (recording.transcriptStatus) {
        TranscriptStatus.SUCCEEDED -> "已转写" to "查看转写"
        TranscriptStatus.QUEUED -> "等待转写" to "取消转写"
        TranscriptStatus.PROCESSING -> "正在转写" to "取消转写"
        TranscriptStatus.NO_SPEECH -> "未识别到有效语音" to "重试"
        TranscriptStatus.FAILED -> "转写失败" to "重试"
        TranscriptStatus.NOT_REQUESTED -> "未转写" to "转写"
    }
    val playing = playback?.isPlaying == true
    val id = recording.recordId
    val duration = playback?.durationMillis?.takeIf { it > 0 } ?: recording.durationMillis
    Column(
        modifier = Modifier.fillMaxWidth()
            .testTag("day_recording_$id")
            .padding(vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(onClick = onPlay, modifier = Modifier.testTag("day_play_$id")) {
                Icon(
                    painter = if (playing) painterResource(R.drawable.ic_pause)
                    else rememberVectorPainter(Icons.Default.PlayArrow),
                    contentDescription = if (playing) "暂停" else "播放",
                    tint = LocalColor,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = formatReviewRecordingTime(recording.recordedAtMillis, zoneId),
                    color = InkColor,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (playback == null) "时长 ${formatDuration(duration)}"
                    else "${formatDuration(playback.positionMillis)} / ${formatDuration(duration)}",
                    color = MutedColor,
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = status,
                    color = when (recording.transcriptStatus) {
                        TranscriptStatus.SUCCEEDED -> LocalColor
                        TranscriptStatus.PROCESSING, TranscriptStatus.QUEUED -> RecordColor
                        TranscriptStatus.FAILED -> MaterialTheme.colorScheme.error
                        else -> MutedColor
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            TextButton(onClick = onAction, modifier = Modifier.testTag("day_transcript_$id")) {
                Text(action)
            }
        }
        if (playback?.error != null) {
            Text(playback.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        } else if (playback != null && duration > 0) {
            Slider(
                value = (playback.positionMillis.toFloat() / duration).coerceIn(0f, 1f),
                onValueChange = onSeek,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private val dayRecordingTime = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.CHINA)

internal fun formatReviewRecordingTime(epochMillis: Long, zoneId: String): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.of(zoneId)).format(dayRecordingTime)
