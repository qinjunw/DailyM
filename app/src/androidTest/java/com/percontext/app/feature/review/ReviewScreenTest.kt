package com.percontext.app.feature.review

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.percontext.app.domain.appearance.AppTheme
import com.percontext.app.domain.dailycontext.DailyContext
import com.percontext.app.domain.dailycontext.DailyContextContent
import com.percontext.app.domain.dailycontext.DailyContextFailureCode
import com.percontext.app.domain.dailycontext.DailyContextRequestResult.ConfirmationRequired
import com.percontext.app.domain.dailycontext.DailyContextRevision
import com.percontext.app.domain.dailycontext.DailyContextScope
import com.percontext.app.domain.dailycontext.DailyContextStatus
import com.percontext.app.domain.dailycontext.localDayRange
import com.percontext.app.domain.dailycontext.revision
import com.percontext.app.domain.llm.LlmSettings
import com.percontext.app.domain.model.RecordingSummary
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.feature.app.LayoutFixture
import com.percontext.app.feature.record.RecordViewModel
import com.percontext.app.ui.theme.PerContextTheme
import java.io.File
import java.util.Calendar
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ReviewScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun selectedDayPlaysTranscribesAndOpensTextWithoutSendingAReview() {
        val events = mutableListOf<String>()
        val actions = DayRecordingActions(
            toggle = {
                events += "play:$it"
                true
            },
            transcribe = { id, _ -> events += "transcribe:$id" },
            transcript = { "当天原文 $it" },
        )
        val recordings = listOf(
            RecordingSummary(
                recordId = "record_2",
                recordedAtMillis = 1_777_777_002_000L,
                durationMillis = 120_000L,
                transcriptStatus = TranscriptStatus.NOT_REQUESTED,
            ),
            RecordingSummary(
                recordId = "record_1",
                recordedAtMillis = 1_777_777_001_000L,
                durationMillis = 60_000L,
                transcriptStatus = TranscriptStatus.SUCCEEDED,
            ),
        )
        composeRule.setContent {
            PerContextTheme {
                ReviewScreen(
                    state = reviewState(recordings),
                    recordingActions = actions,
                    snackbarHostState = SnackbarHostState(),
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectDay = {},
                    onRequestDailyContext = { events += "send" },
                    onOpenSettings = {},
                )
            }
        }

        composeRule.onNodeWithTag("selected_day_recordings").performScrollTo().performClick()

        composeRule.onNodeWithTag("day_recordings_dialog").assertIsDisplayed()
        composeRule.onNodeWithText("已转写").assertIsDisplayed()
        composeRule.onNodeWithText("未转写").assertIsDisplayed()
        composeRule.onNodeWithTag("day_play_record_2").performClick()
        composeRule.onNodeWithText("转写").performClick()
        composeRule.onNodeWithText("查看转写").performClick()
        composeRule.onNodeWithText("当天原文 record_1").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("关闭转写内容").performClick()
        composeRule.runOnIdle { assertEquals(listOf("play:record_2", "transcribe:record_2"), events) }

        composeRule.onNodeWithContentDescription("关闭当天录音").performClick()
        composeRule.onNodeWithTag("day_recordings_dialog").assertDoesNotExist()
    }

    @Test
    fun untranscribedRecordingsOfferRetryAndCancellationBeforeSetupOrGeneration() {
        val events = mutableListOf<String>()
        val pending = RecordingSummary("a", 1_777_777_002_000L, 120_000L, TranscriptStatus.NO_SPEECH)
        val state = mutableStateOf(reviewState(listOf(pending)).copy(providerSettings = LlmSettings()))
        val actions = DayRecordingActions(
            transcribe = { id, _ -> events += "retry:$id" },
            cancel = { events += "cancel:$it" },
        )
        composeRule.setContent {
            PerContextTheme {
                ReviewScreen(
                    state = state.value,
                    snackbarHostState = remember { SnackbarHostState() },
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectDay = {},
                    onRequestDailyContext = { events += "generate" },
                    onOpenSettings = { events += "settings" },
                    recordingActions = actions,
                    onOpenRecorder = { events += "record" },
                )
            }
        }

        composeRule.onNodeWithText("选择录音转写").performScrollTo().performClick()
        composeRule.onNodeWithText("未识别到有效语音").assertIsDisplayed()
        composeRule.onNodeWithText("重试").performClick()
        composeRule.runOnIdle {
            state.value = reviewState(listOf(pending.copy(transcriptStatus = TranscriptStatus.QUEUED)))
        }
        composeRule.onNodeWithText("等待转写").assertIsDisplayed()
        composeRule.onNodeWithText("取消转写").performClick()
        composeRule.onNodeWithContentDescription("关闭当天录音").performClick()
        val partial = reviewState(
            listOf(pending, pending.copy(recordId = "b", transcriptStatus = TranscriptStatus.SUCCEEDED)),
        )
        composeRule.runOnIdle { state.value = partial.copy(providerSettings = LlmSettings()) }
        composeRule.onNodeWithText("设置模型服务").performScrollTo().performClick()
        composeRule.runOnIdle { state.value = partial }
        composeRule.onNodeWithText("2 段录音 · 生成时发送 1 条转写").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("生成回顾").performScrollTo().performClick()
        composeRule.runOnIdle { state.value = reviewState(emptyList()) }
        composeRule.onNodeWithText("这一天没有录音").performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle { state.value = state.value.copy(todayDayKey = state.value.selectedDayKey) }
        composeRule.onNodeWithText("去记录").performScrollTo().performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("retry:a", "cancel:a", "settings", "generate", "record"), events)
        }
    }

    @Test
    fun allThemesKeepSelectedDatesReadableAndThePerchLeavesDateActionsAvailable() {
        val theme = mutableStateOf(AppTheme.SKY)
        val dark = mutableStateOf(false)
        var selectedDay: String? = null
        composeRule.setContent {
            PerContextTheme(theme = theme.value, darkTheme = dark.value) {
                ReviewScreen(
                    state = reviewState(emptyList()),
                    snackbarHostState = SnackbarHostState(),
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectDay = { selectedDay = it },
                    onRequestDailyContext = {},
                    onOpenSettings = {},
                )
            }
        }

        AppTheme.entries.forEach { appTheme ->
            listOf(false, true).forEach { darkTheme ->
                composeRule.runOnIdle {
                    theme.value = appTheme
                    dark.value = darkTheme
                }
                val selectedDate = composeRule.onNodeWithTag("review_day_2026-08-27")
                    .performScrollTo()
                    .assertIsSelected()
                val textLayouts = mutableListOf<TextLayoutResult>()
                composeRule.onNodeWithText("27", useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                        it(textLayouts)
                    }
                val textColor = textLayouts.single().layoutInput.style.color
                val pixels = selectedDate.captureToImage().toPixelMap()
                val colorCounts = mutableMapOf<Int, Int>()
                for (y in 0 until pixels.height) {
                    for (x in 0 until pixels.width) {
                        val color = pixels[x, y].toArgb()
                        colorCounts[color] = colorCounts.getOrDefault(color, 0) + 1
                    }
                }
                val background = Color(colorCounts.maxBy { it.value }.key)
                val contrast = (max(textColor.luminance(), background.luminance()) + 0.05f) /
                    (min(textColor.luminance(), background.luminance()) + 0.05f)
                assertTrue("$appTheme dark=$darkTheme selected date contrast=$contrast", contrast >= 4.5f)

                val panelPixels = composeRule.onNodeWithTag("daily_main_panel").captureToImage().toPixelMap()
                val panelColors = mutableMapOf<Int, Int>()
                for (y in 0 until panelPixels.height step 8) {
                    for (x in 0 until panelPixels.width step 8) {
                        val color = panelPixels[x, y].toArgb()
                        panelColors[color] = panelColors.getOrDefault(color, 0) + 1
                    }
                }
                val panelBackground = Color(panelColors.maxBy { it.value }.key)
                listOf("28", "已有回顾", "有录音", "‹", "›").forEach { label ->
                    val layouts = mutableListOf<TextLayoutResult>()
                    composeRule.onNode(
                        hasText(label) and hasAnyAncestor(hasTestTag("review_calendar")),
                        useUnmergedTree = true,
                    )
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                    val foreground = layouts.single().layoutInput.style.color
                    val ratio = (max(foreground.luminance(), panelBackground.luminance()) + 0.05f) /
                        (min(foreground.luminance(), panelBackground.luminance()) + 0.05f)
                    assertTrue("$appTheme dark=$darkTheme $label contrast=$ratio", ratio >= 4.5f)
                }

                composeRule.onNodeWithTag("review_day_2026-08-28").performClick()
                composeRule.runOnIdle { assertEquals("2026-08-28", selectedDay) }
                composeRule.onNodeWithTag("pidan_perch").assertIsDisplayed()
                composeRule.onNodeWithTag("selected_day_recordings").performScrollTo().performClick()
                composeRule.onNodeWithTag("day_recordings_dialog").assertIsDisplayed()
                composeRule.onNodeWithContentDescription("关闭当天录音").performClick()
            }
        }
    }

    @Test
    fun compactHeightAndLargeTextKeepGenerateReviewReachable() {
        var generated = false
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.6f)) {
                PerContextTheme(theme = AppTheme.SEA_SALT, darkTheme = true) {
                    Box(Modifier.width(360.dp).height(480.dp)) {
                        ReviewScreen(
                            state = reviewState(listOf(transcribed)),
                            snackbarHostState = SnackbarHostState(),
                            onPreviousMonth = {},
                            onNextMonth = {},
                            onSelectDay = {},
                            onRequestDailyContext = { generated = true },
                            onOpenSettings = {},
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithText("生成回顾").performScrollTo().assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertTrue(generated) }
        composeRule.onNodeWithTag("selected_day_recordings").performScrollTo().performClick()
        composeRule.onNodeWithTag("day_recordings_dialog").assertIsDisplayed()
    }

    @Test
    fun selectedDayShowsTheNumberOfSourcesWithoutLongExplanatoryCopy() {
        composeRule.setContent {
            PerContextTheme {
                ReviewScreen(
                    state = reviewState(
                        listOf(
                            RecordingSummary(
                                recordId = "record_1",
                                recordedAtMillis = 1_777_777_001_000L,
                                durationMillis = 60_000L,
                                transcriptStatus = TranscriptStatus.SUCCEEDED,
                            ),
                        ),
                    ),
                    snackbarHostState = SnackbarHostState(),
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectDay = {},
                    onRequestDailyContext = {},
                    onOpenSettings = {},
                )
            }
        }

        composeRule.onNodeWithText("生成回顾").assertIsDisplayed()
        composeRule.onNodeWithText("1 段录音 · 生成时发送 1 条转写").assertIsDisplayed()
        composeRule.onNodeWithText("把当天转写整理成一份可回看的结构化摘要。")
            .assertDoesNotExist()
        composeRule.onNodeWithText("将当天转写发送至你配置的模型服务")
            .assertDoesNotExist()
    }

    @Test
    fun successfulContextRemainsAfterRecordingsAreDeletedAndOpensScrollableOverlay() {
        composeRule.setContent {
            PerContextTheme {
                ReviewScreen(
                    state = reviewState(emptyList()).copy(selectedContext = successfulContext()),
                    snackbarHostState = SnackbarHostState(),
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectDay = {},
                    onRequestDailyContext = {},
                    onOpenSettings = {},
                )
            }
        }

        composeRule.onNodeWithTag("review_context_preview").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("daily_context_dialog").assertIsDisplayed()
        composeRule.onNodeWithText("上一版").assertDoesNotExist()
        composeRule.onNodeWithText("复制全文").assertIsDisplayed()
        composeRule.onNodeWithText("另存 Markdown").assertIsDisplayed()
        composeRule.onNodeWithTag("daily_context_dialog_content").assert(hasScrollAction())
        composeRule.onNode(
            hasText("第一段。\n\n第二段。") and
                hasAnyAncestor(hasTestTag("daily_context_dialog_content")),
        ).assertIsDisplayed()

        composeRule.onNodeWithContentDescription("关闭当天回顾").performClick()
        composeRule.onNodeWithTag("daily_context_dialog").assertDoesNotExist()
        composeRule.onNodeWithTag("review_context_preview").assertIsDisplayed()
    }

    @Test
    fun routeCopiesTheCompletePreviousReviewAndWritesItToTheChosenMarkdownDocument() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val output = File.createTempFile("review", ".md", context.cacheDir)
        val store = ViewModelStore()
        val registry = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this
            var launched: Intent? = null

            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                launched = contract.createIntent(context, input)
                dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(Uri.fromFile(output)))
            }
        }
        val day = "2026-08-31"
        val previous = requireNotNull(successfulContext().copy(dayKey = day).revision())
        val fixture = LayoutFixture(withContext = true)
        lateinit var recordViewModel: RecordViewModel
        val gateway = object : ReviewFeatureGateway by fixture {
            override suspend fun previousDailyContext(dayKey: String) = previous
        }
        lateinit var viewModel: ReviewViewModel
        var copied: String? = null
        try {
            composeRule.runOnUiThread {
                viewModel = ReviewViewModel(gateway) {
                    ReviewTimeSnapshot(localDayRange(day, "Asia/Hong_Kong").startMillis, "Asia/Hong_Kong")
                }
                store.put("review", viewModel)
                recordViewModel = RecordViewModel(fixture, fixture)
                store.put("record", recordViewModel)
            }
            composeRule.setContent {
                val original = LocalClipboard.current
                val clipboard = remember(original) {
                    object : Clipboard by original {
                        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                            copied = clipEntry?.clipData?.getItemAt(0)?.text?.toString()
                        }
                    }
                }
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registry,
                    LocalClipboard provides clipboard,
                ) {
                    PerContextTheme { ReviewRoute(viewModel, recordViewModel, onOpenSettings = {}, onOpenRecorder = {}) }
                }
            }
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithTag("review_context_preview").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("review_context_preview").performScrollTo().performClick()
            composeRule.onNodeWithText("上一版").performClick()
            composeRule.onNodeWithText("复制全文").performClick()
            composeRule.runOnIdle {
                assertTrue(copied.orEmpty().contains(previous.content.title))
                assertTrue(copied.orEmpty().contains("主题 29"))
            }
            composeRule.onNodeWithText("另存 Markdown").performClick()
            composeRule.runOnIdle {
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, registry.launched?.action)
                assertEquals("text/markdown", registry.launched?.type)
                assertTrue(registry.launched?.getStringExtra(Intent.EXTRA_TITLE)?.endsWith(".md") == true)
            }
            composeRule.waitUntil(5_000L) { output.readText().contains("- 主题 29") }
            assertTrue(output.readText().startsWith("# ${previous.content.title}"))
        } finally {
            composeRule.runOnUiThread { store.clear() }
            output.delete()
        }
    }

    @Test
    fun selectedRevisionControlsTheDisplayedContentCopyAndMarkdownExport() {
        val current = successfulContext()
        val latest = requireNotNull(current.revision())
        val previous = latest.copy(
            generatedAtMillis = 0L,
            zoneId = "UTC",
            model = "previous-model",
            content = latest.content.copy(title = "原稿", summary = "上一版的摘要"),
        )
        var loadedDay: String? = null
        var copied: DailyContextRevision? = null
        var exported: DailyContextRevision? = null
        composeRule.setContent {
            PerContextTheme {
                ReviewScreen(
                    state = reviewState(emptyList()).copy(selectedContext = current),
                    snackbarHostState = SnackbarHostState(),
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectDay = {},
                    onRequestDailyContext = {},
                    onOpenSettings = {},
                    previousDailyContext = { day ->
                        loadedDay = day
                        previous
                    },
                    onCopy = { copied = it },
                    onSaveMarkdown = { exported = it },
                )
            }
        }
        composeRule.runOnIdle { assertEquals(null, loadedDay) }
        composeRule.onNodeWithTag("review_context_preview").performScrollTo().performClick()
        composeRule.onNodeWithText("上一版").performClick()
        composeRule.onNodeWithText("原稿").assertIsDisplayed()
        composeRule.onNodeWithText("previous-model", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("上一版的摘要").assertIsDisplayed()
        composeRule.onNodeWithText("复制全文").performClick()
        composeRule.onNodeWithText("另存 Markdown").performClick()
        composeRule.runOnIdle {
            assertEquals(current.dayKey, loadedDay)
            assertEquals(previous, copied)
            assertEquals(previous, exported)
        }

        composeRule.onNodeWithText("当前版").performClick()
        composeRule.onNodeWithText("原稿").assertDoesNotExist()
        composeRule.onNodeWithText("复制全文").performClick()
        composeRule.onNodeWithText("另存 Markdown").performClick()
        composeRule.runOnIdle {
            assertEquals(latest, copied)
            assertEquals(latest, exported)
        }
    }

    @Test
    fun waitingCanBeCancelledBeforeFirstGenerationOrRefreshButNotAfterProcessingStarts() {
        val queued = successfulContext().copy(status = DailyContextStatus.QUEUED, requestId = "waiting")
        val context = mutableStateOf(queued.copy(content = null, structuredJson = null))
        var cancellations = 0
        composeRule.setContent {
            PerContextTheme {
                ReviewScreen(
                    state = reviewState(listOf(transcribed)).copy(selectedContext = context.value),
                    snackbarHostState = remember { SnackbarHostState() },
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectDay = {},
                    onRequestDailyContext = { error("must not send") },
                    onCancelWaiting = { cancellations++ },
                    onOpenSettings = {},
                )
            }
        }
        composeRule.onNodeWithText("取消等待").performScrollTo().performClick()
        composeRule.runOnIdle { context.value = queued }
        composeRule.onNodeWithText("取消等待").performScrollTo().performClick()
        composeRule.onNodeWithText("删除前的回顾").performScrollTo().assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(2, cancellations)
            context.value = queued.copy(status = DailyContextStatus.PROCESSING)
        }
        composeRule.onNodeWithText("取消等待").assertDoesNotExist()
        composeRule.runOnIdle {
            context.value = queued.copy(
                status = DailyContextStatus.FAILED,
                requestId = null,
                failureCode = DailyContextFailureCode.CANCELLED,
            )
        }
        composeRule.onNodeWithText("已取消", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("刷新回顾").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun changesBeforeDeliveryExplainWhyNothingWasSentAndOfferConfirmation() {
        val original = successfulContext().copy(
            status = DailyContextStatus.FAILED,
            failureCode = DailyContextFailureCode.PROVIDER_CHANGED,
        )
        val context = mutableStateOf(original)
        var requests = 0
        composeRule.setContent {
            PerContextTheme {
                ReviewScreen(
                    state = reviewState(listOf(transcribed)).copy(selectedContext = context.value),
                    snackbarHostState = SnackbarHostState(),
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectDay = {},
                    onRequestDailyContext = { requests++ },
                    onOpenSettings = {},
                )
            }
        }

        composeRule.onNodeWithText("模型服务或模型已变化，本次未发送。已保留上次回顾。")
            .performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("删除前的回顾").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("重新确认发送范围").performScrollTo().performClick()
        composeRule.runOnIdle {
            assertEquals(1, requests)
            context.value = original.copy(
                content = null,
                structuredJson = null,
                failureCode = DailyContextFailureCode.SOURCES_CHANGED,
            )
        }

        composeRule.onNodeWithText("转写已变化，本次未发送。").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("重新确认发送范围").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(2, requests) }
    }

    @Test
    fun changedInputExplainsWhichRevisionsRemainAfterRegeneration() {
        val scope = DailyContextScope("2026-08-27", "Asia/Hong_Kong", "input", "provider")
        var confirmed: DailyContextScope? = null
        composeRule.setContent {
            PerContextTheme {
                ReviewScreen(
                    state = reviewState(emptyList()).copy(selectedContext = successfulContext()),
                    snackbarHostState = SnackbarHostState(),
                    onPreviousMonth = {},
                    onNextMonth = {},
                    onSelectDay = {},
                    onRequestDailyContext = {},
                    regenerationConfirmation = ConfirmationRequired(
                        scope, 2, "自定义服务", "https://example.org/v1", "test-model", true,
                    ),
                    onConfirmRegeneration = { confirmed = it },
                    onDismissRegenerationConfirmation = {},
                    onOpenSettings = {},
                )
            }
        }

        composeRule.onNodeWithText("重新生成回顾？").assertIsDisplayed()
        composeRule.onNodeWithText("2 条转写", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("https://example.org/v1", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("test-model", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("每个日期只保留最近两版", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("确认并重新生成").performClick()
        composeRule.runOnIdle { assertTrue(confirmed == scope) }
    }

    private val transcribed = RecordingSummary("a", 1_777_777_002_000L, 30_000L, TranscriptStatus.SUCCEEDED)

    private fun reviewState(recordings: List<RecordingSummary>): ReviewUiState {
        val month = CalendarMonth(2026, Calendar.AUGUST)
        return ReviewUiState(
            month = month,
            days = month.cells().map { cell ->
                ReviewCalendarDay(
                    cell = cell,
                    recordingCount = if (cell.day == 27) recordings.size else 0,
                    hasContext = false,
                )
            },
            selectedDayKey = "2026-08-27",
            providerSettings = LlmSettings(hasApiKey = true),
            selectedRecordings = recordings,
            selectedContext = null,
            todayDayKey = "2026-08-28",
            zoneId = "Asia/Hong_Kong",
        )
    }

    private fun successfulContext() = DailyContext(
        dayKey = "2026-08-27",
        zoneId = "Asia/Hong_Kong",
        content = DailyContextContent(
            title = "删除前的回顾",
            summary = "第一段。\n\n第二段。",
            topics = List(30) { index -> "主题 ${index + 1}" },
            ideas = emptyList(),
            questions = emptyList(),
            decisions = emptyList(),
            todos = emptyList(),
        ),
        structuredJson = "{}",
        providerId = "deepseek",
        model = "deepseek-v4-flash",
        status = DailyContextStatus.SUCCEEDED,
        inputFingerprint = "fingerprint",
        sourceCount = 0,
        generatedAtMillis = 1L,
        updatedAtMillis = 1L,
    )
}
