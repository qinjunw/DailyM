package com.percontext.app.feature.review

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.percontext.app.domain.dailycontext.DailyContext
import com.percontext.app.domain.dailycontext.DailyContextContent
import com.percontext.app.domain.dailycontext.DailyContextFailureCode
import com.percontext.app.domain.dailycontext.DailyContextRequestResult.ConfirmationRequired
import com.percontext.app.domain.dailycontext.DailyContextRevision
import com.percontext.app.domain.dailycontext.DailyContextStatus
import com.percontext.app.ui.theme.HairlineColor
import com.percontext.app.ui.theme.InkColor
import com.percontext.app.ui.theme.LocalColor
import com.percontext.app.ui.theme.MutedColor
import com.percontext.app.ui.theme.SurfaceColor

internal fun DailyContextFailureCode.confirmationMessage(): String? = when (this) {
    DailyContextFailureCode.SOURCES_CHANGED -> "转写已变化，本次未发送。"
    DailyContextFailureCode.PROVIDER_CHANGED -> "模型服务或模型已变化，本次未发送。"
    DailyContextFailureCode.UNCONFIRMED -> "无法核实原任务的发送范围，本次未发送。"
    else -> null
}

@Composable
internal fun DailyContextPreview(
    context: DailyContext,
    onOpen: () -> Unit,
    onRefresh: (() -> Unit)?,
    nextStep: String?,
) {
    val content = requireNotNull(context.content)
    val refreshing = context.status == DailyContextStatus.QUEUED ||
        context.status == DailyContextStatus.PROCESSING
    Column(modifier = Modifier.fillMaxWidth()) {
        when {
            refreshing -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text("正在刷新…", color = MutedColor, style = MaterialTheme.typography.labelMedium)
                }
                Spacer(Modifier.height(8.dp))
            }
            context.status == DailyContextStatus.FAILED -> {
                Text(
                    text = context.failureCode?.confirmationMessage()?.plus("已保留上次回顾。")
                        ?: "刷新失败，显示上次回顾",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelMedium,
                )
                Spacer(Modifier.height(8.dp))
            }
            else -> Unit
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onOpen)
                .testTag("review_context_preview"),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = content.title,
                    modifier = Modifier.weight(1f),
                    color = InkColor,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text("›", color = MutedColor, fontSize = 24.sp)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = content.summary,
                color = InkColor,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            DailyContextSectionPreview(content)
        }
        Spacer(Modifier.height(12.dp))
        if (onRefresh == null) {
            Text("没有可用于刷新的转写，原回顾仍可查看和导出", color = MutedColor)
            return@Column
        }
        OutlinedButton(
            onClick = onRefresh,
            enabled = !refreshing,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                when {
                    refreshing -> "刷新中…"
                    nextStep != null -> nextStep
                    context.failureCode?.requiresConfirmation == true -> "重新确认发送范围"
                    context.status == DailyContextStatus.FAILED -> "重试刷新"
                    else -> "刷新回顾"
                },
            )
        }
    }
}

@Composable
private fun DailyContextSectionPreview(content: DailyContextContent) {
    val section = dailyContextSections(content).firstOrNull() ?: return
    Spacer(Modifier.height(14.dp))
    Text(
        text = section.first,
        color = LocalColor,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
    )
    Spacer(Modifier.height(5.dp))
    section.second.take(2).forEach { item ->
        Text(
            text = "· $item",
            color = InkColor,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun DailyContextDialog(
    current: DailyContextRevision,
    previous: DailyContextRevision?,
    snackbarHostState: SnackbarHostState,
    onCopy: (DailyContextRevision) -> Unit,
    onSaveMarkdown: (DailyContextRevision) -> Unit,
    onDismiss: () -> Unit,
) {
    var showPrevious by remember(current) { mutableStateOf(false) }
    val selected = if (showPrevious && previous != null) previous else current
    val content = selected.content
    val scroll = remember(selected) { ScrollState(0) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .testTag("daily_context_backdrop")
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
                    .heightIn(min = 260.dp, max = 640.dp)
                    .pointerInput(Unit) { detectTapGestures(onTap = {}) }
                    .testTag("daily_context_dialog"),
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
                                text = "当天回顾",
                                color = InkColor,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = selected.dayKey.toChineseDate(),
                                color = MutedColor,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭当天回顾",
                                tint = MutedColor,
                            )
                        }
                    }
                    if (previous != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = !showPrevious,
                                onClick = { showPrevious = false },
                                label = { Text("当前版") },
                            )
                            FilterChip(
                                selected = showPrevious,
                                onClick = { showPrevious = true },
                                label = { Text("上一版") },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider(color = HairlineColor)
                    Spacer(Modifier.height(12.dp))
                    Box(Modifier.weight(1f)) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(scroll)
                                .testTag("daily_context_dialog_content")
                                .padding(end = 8.dp),
                        ) {
                            Text(
                                text = content.title,
                                color = InkColor,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = selected.metadata(),
                                color = MutedColor,
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = content.summary,
                                color = InkColor,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            DailyContextSections(content)
                        }
                        SnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter))
                    }
                    HorizontalDivider(color = HairlineColor)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        TextButton(onClick = { onCopy(selected) }) { Text("复制全文") }
                        TextButton(onClick = { onSaveMarkdown(selected) }) { Text("另存 Markdown") }
                    }
                }
            }
        }
    }
}

@Composable
private fun DailyContextSections(content: DailyContextContent) {
    dailyContextSections(content).forEach { (title, items) ->
        Spacer(Modifier.height(18.dp))
        Text(
            text = title,
            color = LocalColor,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        items.forEach { item ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("·", color = MutedColor)
                Text(item, color = InkColor, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun RegenerationConfirmationDialog(
    confirmation: ConfirmationRequired,
    replacing: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (replacing) "重新生成回顾？" else "确认发送范围") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (confirmation.changedAgain) {
                    Text("转写或模型服务再次变化，请重新确认。")
                }
                val scope = confirmation.scope
                Text("将 ${scope.dayKey}（${scope.zoneId}）的 ${confirmation.sourceCount} 条转写发送至")
                Text("${confirmation.providerName}\n${confirmation.baseUrl}\n模型：${confirmation.model}")
                if (replacing) {
                    Text("生成成功后，当前回顾将保留为上一版。每个日期只保留最近两版。")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(if (replacing) "确认并重新生成" else "确认并生成")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}
