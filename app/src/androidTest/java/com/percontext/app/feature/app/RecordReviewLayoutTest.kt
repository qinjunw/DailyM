package com.percontext.app.feature.app

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.percontext.app.core.media.PlaybackController
import com.percontext.app.core.media.PlaybackState
import com.percontext.app.domain.appearance.AppTheme
import com.percontext.app.domain.appearance.AppearanceSettings
import com.percontext.app.domain.appearance.AppearanceSettingsRepository
import com.percontext.app.domain.appearance.ThemeMode
import com.percontext.app.domain.dailycontext.DailyContext
import com.percontext.app.domain.dailycontext.DailyContextApproval
import com.percontext.app.domain.dailycontext.DailyContextContent
import com.percontext.app.domain.dailycontext.DailyContextRequestResult
import com.percontext.app.domain.dailycontext.DailyContextStatus
import com.percontext.app.domain.dailycontext.LocalDateRange
import com.percontext.app.domain.dailycontext.dayKeyAt
import com.percontext.app.domain.dailycontext.localDayRange
import com.percontext.app.domain.llm.LlmProviderPresets
import com.percontext.app.domain.llm.LlmSettings
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.RecordingSummary
import com.percontext.app.domain.model.RecordingWindow
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.PendingSave
import com.percontext.app.domain.recording.RecordingDeletion
import com.percontext.app.domain.recording.RecordingFeatureGateway
import com.percontext.app.domain.recording.RecordingSession
import com.percontext.app.feature.record.RecordViewModel
import com.percontext.app.feature.review.ReviewFeatureGateway
import com.percontext.app.feature.review.ReviewTimeProvider
import com.percontext.app.feature.review.ReviewTimeSnapshot
import com.percontext.app.feature.review.ReviewViewModel
import com.percontext.app.feature.settings.AppearanceViewModel
import com.percontext.app.feature.settings.ProviderSettingsGateway
import com.percontext.app.feature.settings.SettingsViewModel
import com.percontext.app.ui.theme.LocalColor
import com.percontext.app.ui.theme.PerContextTheme
import com.percontext.app.ui.theme.RecordColor
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RecordReviewLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val viewModels = ViewModelStore()
    private var density = 1f
    private var fontScale = 1f
    private var recordingMarkerColor = Color.Unspecified
    private var contextMarkerColor = Color.Unspecified
    private lateinit var fixture: LayoutFixture

    @After
    fun clearViewModels() = composeRule.runOnUiThread { viewModels.clear() }

    @Test
    fun shortScreenShowsTheFullStopButtonAndKeepsCalendarNavigationReachable() {
        showApp(width = 360, height = 672, fontScale = 1f, withContext = false)
        assertFullyVisible("recording_card_layout_1")
        assertFirstScreenControls("short")
        val original = anchors()
        selectTab("回顾")
        assertAnchors(original, anchors())
        assertFullyVisible("previous_month")
        assertFullyVisible("next_month")
        composeRule.onNodeWithTag("previous_month").performClick()
        composeRule.onNodeWithText("2026 年 7 月").assertIsDisplayed()
        composeRule.onNodeWithTag("next_month").performClick()
        composeRule.onNodeWithText("2026 年 8 月").assertIsDisplayed()
        composeRule.onNodeWithTag("review_day_2026-08-31").performScrollTo().performClick()
        composeRule.onNodeWithTag("selected_day_recordings").performScrollTo().assertIsDisplayed()
        assertAnchors(original, anchors())
    }

    @Test
    fun shortScreenKeepsTheFirstRetryAndCancelActionsInView() {
        showApp(width = 360, height = 672, fontScale = 1f, withContext = false)
        composeRule.runOnIdle { fixture.setFirstStatus(TranscriptStatus.NO_SPEECH) }
        assertFullyVisible("recording_card_layout_1")
        composeRule.onNodeWithText("未识别到有效语音").assertIsDisplayed()
        evidence("short-retry", anchors())
        composeRule.onNodeWithText("重试转写").performClick()
        assertFullyVisible("recording_card_layout_1")
        composeRule.onNodeWithText("取消转写").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("layout_1"), fixture.transcriptionRequests)
            assertEquals(listOf("layout_1"), fixture.cancelRequests)
        }
    }

    @Test
    fun shortScreenWithLargerTextCanStopWithoutScrolling() {
        showApp(width = 360, height = 672, fontScale = 1.6f, withContext = false)
        assertFirstScreenControls("short-large")
    }

    private fun assertFirstScreenControls(name: String) {
        val original = anchors()
        assertFullyVisible("recording_action_button")
        evidence("$name-ready", original)
        composeRule.runOnIdle {
            fixture.recordingSession.value = RecordingSession.Recording(System.currentTimeMillis() - 3_600_000L)
        }
        composeRule.waitForIdle()
        assertAnchors(original, anchors())
        assertEquals(0f, scrollPosition("daily_panel_scroll"), 0.001f)
        listOf("recording_timer", "recording_status", "recording_action_button").forEach { tag ->
            assertFullyVisible(tag)
            assertContains(bounds("daily_main_panel"), bounds(tag))
        }
        evidence("$name-stop", anchors())
        composeRule.onNodeWithContentDescription("停止录音").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, fixture.stopRequests) }
    }

    @Test
    fun cancellingATranscriptionReachesTheSessionForThatRecording() {
        showApp(width = 392, height = 800, fontScale = 1f, withContext = false)
        composeRule.runOnIdle { fixture.setFirstStatus(TranscriptStatus.QUEUED) }
        composeRule.onNodeWithText("等待转写").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("取消转写").performClick()
        composeRule.runOnIdle { assertEquals(listOf("layout_1"), fixture.cancelRequests) }
    }

    @Test
    fun recordingOnlyOpensTheOtherPagesWhenRequested() {
        showApp(width = 392, height = 800, fontScale = 1f, withContext = false)
        composeRule.onNodeWithContentDescription("开始录音").assertIsDisplayed()
        composeRule.runOnIdle {
            assertFalse(fixture.review.isInitialized())
            assertFalse(fixture.preferences.isInitialized())
        }
        selectTab("回顾")
        composeRule.onNodeWithTag("selected_day_recordings").assertIsDisplayed()
        composeRule.runOnIdle {
            assertTrue(fixture.review.isInitialized())
            assertFalse(fixture.preferences.isInitialized())
        }
        composeRule.onNodeWithContentDescription("打开设置").performClick()
        composeRule.onNodeWithText("外观").assertIsDisplayed()
        composeRule.runOnIdle { assertTrue(fixture.preferences.isInitialized()) }
    }

    @Test
    fun reviewActionsUseTheSamePlayerAndQueueAndKeepTheDayAfterSetup() {
        showApp(width = 360, height = 672, fontScale = 1f, withContext = false, today = 27)
        composeRule.runOnIdle {
            fixture.setFirstStatus(TranscriptStatus.NOT_REQUESTED)
            fixture.providerSettings.value = LlmSettings()
        }
        selectTab("回顾")
        composeRule.onNodeWithTag("review_day_2026-08-31").performScrollTo().performClick()
        composeRule.onNodeWithText("设置模型服务").performScrollTo().performClick()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("模型服务"))
        composeRule.runOnIdle { fixture.providerSettings.value = LlmSettings(hasApiKey = true) }
        androidx.test.espresso.Espresso.pressBack()
        composeRule.onNodeWithTag("selected_day_date", useUnmergedTree = true).assertTextEquals("2026 年 8 月 31 日")
        composeRule.onNodeWithText("12 段录音 · 生成时发送 11 条转写").performScrollTo().assertIsDisplayed()
        evidence("short-review", anchors())
        composeRule.onNodeWithTag("selected_day_recordings").performClick()
        composeRule.onNodeWithTag("day_play_layout_1").performClick()
        composeRule.onNodeWithContentDescription("暂停").assertIsDisplayed()
        composeRule.onNodeWithTag("day_transcript_layout_1").performClick()
        composeRule.onNodeWithText("等待转写").assertIsDisplayed()
        composeRule.onNodeWithText("取消转写").performClick()
        composeRule.onNodeWithContentDescription("关闭当天录音").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("layout_1"), fixture.playRequests)
            assertEquals(listOf("layout_1"), fixture.transcriptionRequests)
            assertEquals(listOf("layout_1"), fixture.cancelRequests)
            assertEquals(PlaybackState(), fixture.state.value)
            assertTrue(fixture.reviewRequests.isEmpty())
        }
    }

    @Test
    fun scrollingLoadsTheOldestRecordAcrossThreeWindows() {
        showApp(width = 392, height = 800, fontScale = 1f, withContext = false)
        composeRule.runOnIdle { fixture.extendHistory(63) }
        composeRule.onNodeWithText("63 条").assertIsDisplayed()
        listOf(30, 60, 63).forEach { index ->
            val item = "recording_card_layout_$index"
            composeRule.onNodeWithTag("recent_records_list").performScrollToNode(hasTestTag(item))
            composeRule.onNodeWithTag(item).performScrollTo().assertIsDisplayed()
        }
        composeRule.runOnIdle { assertEquals(listOf(30, 60, 90), fixture.windows) }
    }

    @Test
    fun pendingSaveOnlyReturnsToTheTopWhenANewRecordingNeedsAttention() {
        showApp(width = 392, height = 800, fontScale = 1f, withContext = false)
        val first = PendingSave("record_pending", "content://media/1", 1L, 1_500L)
        composeRule.runOnIdle { fixture.pendingSaves.value = listOf(first) }
        composeRule.onNodeWithText("另存一份").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("recent_records_list")
            .performScrollToNode(hasTestTag("recording_card_layout_8"))
        val before = bounds("recording_card_layout_8")
        selectTab("回顾")
        selectTab("记录")
        assertRect(before, bounds("recording_card_layout_8"))
        composeRule.onNodeWithContentDescription("打开设置").performClick()
        androidx.test.espresso.Espresso.pressBack()
        assertRect(before, bounds("recording_card_layout_8"))
        composeRule.runOnIdle {
            fixture.pendingSaves.value = listOf(PendingSave("record_new", "content://media/2", 2L, 2_000L), first)
        }
        composeRule.onNodeWithText("最近记录").assertIsDisplayed()
    }

    @Test
    fun standardScreenPreservesCrossPageAnchorsAndBothScrolledLists() {
        showApp(width = 392, height = 800, fontScale = 1f, withContext = true)
        val original = anchors()
        evidence("normal-01-record", original)
        composeRule.onNodeWithTag("recent_records_list")
            .performScrollToNode(hasTestTag("recording_card_layout_8"))
        val recordPosition = bounds("recording_card_layout_8")
        assertAnchors(original, anchors())

        selectTab("回顾")
        assertAnchors(original, anchors())
        evidence("normal-02-review", anchors())
        val label = bounds("review_section_label")
        assertTrue(label.top >= bounds("pidan_perch").bottom)
        composeRule.onNodeWithText("刷新回顾").performScrollTo().assertIsDisplayed()
        val reviewPosition = scrollPosition("review_details_list")
        assertTrue(reviewPosition > 0f)
        assertAnchors(original, anchors())
        evidence("normal-03-review-scrolled", anchors())

        selectTab("记录")
        assertAnchors(original, anchors())
        assertRect(recordPosition, bounds("recording_card_layout_8"))
        evidence("normal-04-record-return", anchors())
        selectTab("回顾")
        assertAnchors(original, anchors())
        assertEquals(reviewPosition, scrollPosition("review_details_list"), 0.001f)
        evidence("normal-05-review-return", anchors())
        composeRule.onNodeWithTag("review_day_2026-08-27").performScrollTo().performClick()
        composeRule.onNodeWithTag("selected_day_date", useUnmergedTree = true).assertTextEquals("2026 年 8 月 27 日")
        selectTab("记录")
        selectTab("回顾")
        composeRule.onNodeWithTag("selected_day_date", useUnmergedTree = true).assertTextEquals("2026 年 8 月 27 日")
        assertAnchors(original, anchors())
    }

    @Test
    fun compactLargeTextKeepsSixthWeekAndDateSourceGenerateActionsReachable() {
        showApp(width = 360, height = 480, fontScale = 1.6f, withContext = false, today = 27)
        val original = anchors()
        evidence("compact-01-record", original)
        composeRule.onNodeWithTag("recording_action_button").performScrollTo()
        val recordPanelPosition = scrollPosition("daily_panel_scroll")
        assertTrue(recordPanelPosition > 0f)
        composeRule.onNodeWithTag("recent_records_list")
            .performScrollToNode(hasTestTag("recording_card_layout_8"))
        val recordPosition = bounds("recording_card_layout_8")
        selectTab("回顾")
        assertAnchors(original, anchors())
        evidence("compact-02-review-top", anchors())
        composeRule.onNodeWithTag("previous_month").performScrollTo().performClick()
        composeRule.onNodeWithText("2026 年 7 月").assertExists()
        composeRule.onNodeWithTag("next_month").performScrollTo().performClick()
        composeRule.onNodeWithText("2026 年 8 月").assertExists()
        composeRule.onNodeWithTag("review_day_2026-08-31").performScrollTo().performClick()
        assertFullyVisible("review_day_2026-08-31")
        composeRule.onNodeWithTag("selected_day_date", useUnmergedTree = true).assertTextEquals("2026 年 8 月 31 日")
        composeRule.onNodeWithTag("calendar_legend").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("已有回顾").assertIsDisplayed()
        composeRule.onNodeWithText("有录音").assertIsDisplayed()
        assertAnchors(original, anchors())
        evidence("compact-03-review-sixth-week", anchors())
        val reviewPanelPosition = scrollPosition("daily_panel_scroll")
        assertTrue(reviewPanelPosition > 0f)
        composeRule.onNodeWithText("生成回顾").performScrollTo().assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(listOf("2026-08-31"), fixture.reviewRequests) }
        composeRule.onNodeWithTag("selected_day_recordings").performScrollTo().performClick()
        composeRule.onNodeWithTag("day_recordings_dialog").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("关闭当天录音").performClick()
        assertEquals(reviewPanelPosition, scrollPosition("daily_panel_scroll"), 0.001f)
        composeRule.onNodeWithContentDescription("打开设置").performClick()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("模型服务"))
        composeRule.onNodeWithText("模型服务").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        assertAnchors(original, anchors())
        val reviewAfterSettings = scrollPosition("daily_panel_scroll")
        assertEquals(reviewPanelPosition, reviewAfterSettings, 0.001f)
        selectTab("记录")
        assertAnchors(original, anchors())
        val recordAfterTab = scrollPosition("daily_panel_scroll")
        assertEquals(recordPanelPosition, recordAfterTab, 0.001f)
        assertRect(recordPosition, bounds("recording_card_layout_8"))
        evidence("compact-04-record-return", anchors())
        selectTab("回顾")
        assertAnchors(original, anchors())
        val reviewAfterTab = scrollPosition("daily_panel_scroll")
        assertEquals(reviewPanelPosition, reviewAfterTab, 0.001f)
        composeRule.onNodeWithTag("selected_day_date", useUnmergedTree = true).assertTextEquals("2026 年 8 月 31 日")
        evidence("compact-05-review-return", anchors())
        writeEvidenceJson("compact-scroll-restoration.json", JSONObject()
            .put("recordBeforeTabPx", recordPanelPosition).put("recordAfterTabPx", recordAfterTab)
            .put("reviewBeforeSettingsPx", reviewPanelPosition).put("reviewAfterSettingsPx", reviewAfterSettings)
            .put("reviewAfterTabPx", reviewAfterTab))
    }

    @Test
    fun compactCalendarShowsCompleteRecordingAndContextMarkersInTheSixthWeek() {
        showApp(width = 360, height = 480, fontScale = 1.6f, withContext = true, today = 27)
        val context = fixture.dailyContexts.value
        selectTab("回顾")
        listOf(false, true).forEach { hasContext ->
            composeRule.runOnIdle { fixture.dailyContexts.value = if (hasContext) context else emptyList() }
            listOf(true, false).forEach { selected ->
                val day = if (selected) "31" else "27"
                composeRule.onNodeWithTag("review_day_2026-08-$day").performScrollTo().performClick()
                composeRule.onNodeWithTag("review_day_2026-08-31").performScrollTo()
                composeRule.onNodeWithTag("calendar_legend").performScrollTo()
                val name = "marker-${if (hasContext) "context" else "recording"}-${if (selected) "selected" else "unselected"}"
                assertCompleteMarker(name, if (hasContext) contextMarkerColor else recordingMarkerColor)
                evidence(name, anchors())
            }
        }
    }

    @Test
    fun compactHeroStatesWrapTextAndContainHighVolumeRippleWithoutMovingTheFrame() {
        showApp(width = 360, height = 480, fontScale = 1.6f, withContext = false)
        val original = anchors()
        val longError = "合成错误：这是一段需要完整换行并可以滚动查看的错误说明。".repeat(12) + "\n末尾校验 END731"
        val states = listOf(
            "starting" to RecordingSession.Starting,
            "recording" to RecordingSession.Recording(System.currentTimeMillis() - 360_000_000L),
            "stopping" to RecordingSession.Stopping,
            "failed" to RecordingSession.Failed(longError),
            "idle" to RecordingSession.Idle,
        )
        states.forEach { (name, state) ->
            composeRule.runOnIdle {
                fixture.recordingInputLevel.value = 1f
                fixture.recordingSession.value = state
            }
            composeRule.waitForIdle()
            assertAnchors(original, anchors())
            listOf("recording_timer", "recording_status").forEach { tag ->
                val layouts = mutableListOf<TextLayoutResult>()
                composeRule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                    it(layouts)
                }
                assertFalse("$name $tag clips text", layouts.single().hasVisualOverflow)
            }
            if (state is RecordingSession.Failed) {
                composeRule.onNodeWithTag("recording_status").assertTextEquals(longError)
                assertTextCharacterReachable("hero-failed-text-start", 0)
                assertTextCharacterReachable("hero-failed-text-tail", longError.lastIndex)
            }
            composeRule.onNodeWithTag("recording_action_button").performScrollTo()
            assertFullyVisible("recording_action_button")
            if (state is RecordingSession.Recording) {
                val ripple = composeRule.onNodeWithTag("recording_ripple").fetchSemanticsNode()
                val area = composeRule.onNodeWithTag("recording_action_area").fetchSemanticsNode()
                assertEquals(area.size, ripple.size)
                evidence("hero-recording-high-volume", anchors())
            }
            if (state is RecordingSession.Failed) {
                assertTrue(scrollMaximum("daily_panel_scroll") > 0f)
                evidence("hero-failed-long-message", anchors())
            }
        }
        composeRule.onNodeWithTag("recording_action_button").performClick()
        composeRule.runOnIdle { assertEquals(1, fixture.startRequests) }
    }

    @Test
    fun sampledHighVolumeRippleFramesKeepChangedPixelsInsideTheActionArea() {
        showApp(width = 392, height = 800, fontScale = 1f, withContext = false)
        val original = anchors()
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.runOnIdle {
                fixture.recordingInputLevel.value = 1f
                fixture.recordingSession.value = RecordingSession.Recording(System.currentTimeMillis())
            }
            composeRule.mainClock.advanceTimeBy(160)
            composeRule.waitForIdle()
            assertFullyVisible("recording_action_area")
            val viewportOrigin = composeRule.onNodeWithTag("layout_test_viewport").fetchSemanticsNode().positionInRoot
            val action = bounds("recording_action_area").translate(-viewportOrigin)
            val margin = 6f * density
            val firstClock = composeRule.mainClock.currentTime
            val first = evidence("ripple-phase-0", anchors()).toPixelMap()
            val samples = JSONArray()
            var changedInside = 0
            for (frame in 1..4) {
                composeRule.mainClock.advanceTimeBy(220)
                composeRule.waitForIdle()
                assertAnchors(original, anchors())
                val pixels = evidence("ripple-phase-$frame", anchors()).toPixelMap()
                var inside = 0
                var outside = 0
                for (y in floor(action.top - margin).toInt()..ceil(action.bottom + margin).toInt()) {
                    for (x in floor(action.left - margin).toInt()..ceil(action.right + margin).toInt()) {
                        val a = first[x, y].toArgb()
                        val b = pixels[x, y].toArgb()
                        val difference = listOf(0, 8, 16).maxOf { shift ->
                            abs(((a shr shift) and 255) - ((b shr shift) and 255))
                        }
                        if (difference > 2) {
                            if (x + 0.5f >= action.left && x + 0.5f < action.right &&
                                y + 0.5f >= action.top && y + 0.5f < action.bottom) inside++ else outside++
                        }
                    }
                }
                samples.put(JSONObject().put("frame", frame).put("clockMs", composeRule.mainClock.currentTime)
                    .put("changedInsidePixels", inside).put("changedOutsidePixels", outside))
                changedInside += inside
                assertEquals("frame $frame changes outside the action area", 0, outside)
            }
            writeEvidenceJson("ripple-sampled-boundaries.json", JSONObject()
                .put("scope", "5 controlled frames; RGB change >2 within a 6dp band around the action area")
                .put("actionBoundsPx", rect(action)).put("inspectionBoundsPx", rect(action.inflate(margin)))
                .put("initialClockMs", firstClock).put("samples", samples))
            assertTrue("sampled ripple frames must visibly change", changedInside > 0)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    private fun showApp(width: Int, height: Int, fontScale: Float, withContext: Boolean, today: Int = 31) {
        this.fontScale = fontScale
        fixture = LayoutFixture(withContext)
        val appContent = composeRule.runOnUiThread { fixture.appContent(viewModels, today) }
        composeRule.setContent {
            val screenDensity = LocalDensity.current
            density = screenDensity.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                PerContextTheme {
                    recordingMarkerColor = RecordColor
                    contextMarkerColor = LocalColor
                    Box(Modifier.requiredSize(width.dp, height.dp).testTag("layout_test_viewport")) {
                        appContent()
                    }
                }
            }
        }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText("12 条").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun selectTab(label: String) {
        composeRule.onNode(hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            .performClick()
        composeRule.waitForIdle()
    }

    private fun bounds(tag: String): Rect = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun anchors(): Map<String, Rect> = listOf(
        "app_header_settings", "daily_main_panel", "pidan_perch", "pidan_platform",
    ).associateWith { tag ->
        composeRule.onNodeWithTag(tag).assertIsDisplayed()
        assertFullyVisible(tag)
        bounds(tag)
    }

    private fun assertAnchors(expected: Map<String, Rect>, actual: Map<String, Rect>) {
        expected.forEach { (tag, rect) -> assertRect(rect, requireNotNull(actual[tag])) }
    }

    private fun assertRect(expected: Rect, actual: Rect) {
        listOf(expected.left to actual.left, expected.top to actual.top,
            expected.right to actual.right, expected.bottom to actual.bottom).forEach { (a, b) ->
            assertEquals(a, b, density)
        }
    }

    private fun assertFullyVisible(tag: String) {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        assertEquals("$tag width", node.size.width.toFloat(), node.boundsInRoot.width, 1f)
        assertEquals("$tag height", node.size.height.toFloat(), node.boundsInRoot.height, 1f)
    }

    private fun scrollPosition(tag: String): Float = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        .config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun scrollMaximum(tag: String): Float = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        .config[SemanticsProperties.VerticalScrollAxisRange].maxValue()

    private fun evidence(name: String, anchors: Map<String, Rect>): ImageBitmap {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(requireNotNull(context.getExternalFilesDir(null)), "layout-align-fix-qa")
        assertTrue(directory.isDirectory || directory.mkdirs())
        val image = composeRule.onNodeWithTag("layout_test_viewport").captureToImage()
        val bitmap = image.asAndroidBitmap()
        File(directory, "$name.png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        val viewport = composeRule.onNodeWithTag("layout_test_viewport").fetchSemanticsNode().size
        val values = JSONObject().put("density", density).put("fontScale", fontScale)
            .put("viewportDp", JSONArray(listOf(viewport.width / density, viewport.height / density)))
            .put("recordingState", fixture.recordingSession.value::class.simpleName)
            .put("clockMs", composeRule.mainClock.currentTime)
            .put("panelScrollPx", scrollPosition("daily_panel_scroll"))
        anchors.forEach { (tag, r) ->
            values.put(tag, JSONArray(listOf(r.left / density, r.top / density, r.right / density, r.bottom / density)))
        }
        File(directory, "$name-bounds.json").writeText(values.toString(2))
        return image
    }

    private fun assertCompleteMarker(name: String, expectedColor: Color) {
        val marker = composeRule.onNodeWithTag("review_day_marker_2026-08-31", useUnmergedTree = true)
        val node = marker.fetchSemanticsNode()
        val text = composeRule.onNodeWithTag("review_day_text_2026-08-31", useUnmergedTree = true)
            .fetchSemanticsNode()
        val expected = expectedColor.toArgb()
        // Sample the resting marker after the click indication has faded.
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitUntil(3_000) {
            val pixels = marker.captureToImage().toPixelMap()
            pixels[pixels.width / 2, pixels.height / 2].toArgb() == expected
        }
        val captured = marker.captureToImage()
        val image = captured.toPixelMap()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(requireNotNull(context.getExternalFilesDir(null)), "layout-align-fix-qa")
        File(directory, "$name-marker.png").outputStream().use {
            assertTrue(captured.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        var coloredPixels = 0
        for (y in 0 until image.height) for (x in 0 until image.width) {
            if (image[x, y].toArgb() == expected) coloredPixels++
        }
        val expectedSize = with(Density(density)) { 5.dp.roundToPx() }
        val report = JSONObject().put("density", density).put("fontScale", fontScale)
            .put("expectedMarkerSizePx", expectedSize)
            .put("markerLayoutSizePx", JSONArray(listOf(node.size.width, node.size.height)))
            .put("markerVisibleBoundsPx", rect(node.boundsInRoot))
            .put("dateTextLayoutSizePx", JSONArray(listOf(text.size.width, text.size.height)))
            .put("dateCellBoundsPx", rect(bounds("review_day_2026-08-31")))
            .put("panelBoundsPx", rect(bounds("daily_main_panel")))
            .put("expectedMarkerArgb", expected).put("exactColorPixels", coloredPixels)
            .put("centerArgb", image[image.width / 2, image.height / 2].toArgb())
        writeEvidenceJson("$name-marker.json", report)
        assertEquals("$name requested marker width", expectedSize, node.size.width)
        assertEquals("$name requested marker height", expectedSize, node.size.height)
        assertEquals("$name marker width", node.size.width.toFloat(), node.boundsInRoot.width, 1f)
        assertEquals("$name marker height", node.size.height.toFloat(), node.boundsInRoot.height, 1f)
        listOf(bounds("review_day_2026-08-31"), bounds("daily_main_panel")).forEach { parent ->
            assertContains(parent, node.boundsInRoot)
        }
        assertTrue("$name marker color is missing", coloredPixels >= 4)
        assertEquals("$name marker center color", expected, image[image.width / 2, image.height / 2].toArgb())
    }

    private fun assertTextCharacterReachable(name: String, index: Int) {
        val text = composeRule.onNodeWithTag("recording_status")
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("long error should span multiple lines", layout.lineCount > 8)
        val character = layout.getBoundingBox(index)
        val target = character.translate(text.fetchSemanticsNode().positionInRoot)
        val panel = bounds("daily_main_panel")
        composeRule.onNodeWithTag("daily_panel_scroll").performSemanticsAction(SemanticsActions.ScrollBy) {
            it(0f, target.center.y - panel.center.y)
        }
        composeRule.waitForIdle()
        val visibleCharacter = character.translate(text.fetchSemanticsNode().positionInRoot)
        writeEvidenceJson("$name-text.json", JSONObject().put("characterIndex", index)
            .put("textLength", layout.layoutInput.text.length).put("lineCount", layout.lineCount)
            .put("characterBoundsPx", rect(visibleCharacter)).put("panelBoundsPx", rect(panel)))
        evidence(name, anchors())
        assertContains(panel, visibleCharacter)
    }

    private fun assertContains(parent: Rect, child: Rect) {
        assertTrue("$child is outside $parent", child.left >= parent.left - 1 && child.top >= parent.top - 1 &&
            child.right <= parent.right + 1 && child.bottom <= parent.bottom + 1)
    }

    private fun rect(r: Rect) = JSONArray(listOf(r.left, r.top, r.right, r.bottom))

    private fun writeEvidenceJson(name: String, values: JSONObject) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(requireNotNull(context.getExternalFilesDir(null)), "layout-align-fix-qa")
        assertTrue(directory.isDirectory || directory.mkdirs())
        File(directory, name).writeText(values.toString(2))
    }
}

internal class LayoutFixture(withContext: Boolean, recordCount: Int = 12) : RecordingFeatureGateway, PlaybackController,
    ReviewFeatureGateway, ProviderSettingsGateway, AppearanceSettingsRepository {
    lateinit var review: Lazy<ReviewViewModel>
        private set
    lateinit var preferences: Lazy<SettingsViewModel>
        private set

    fun appContent(viewModels: ViewModelStore, today: Int = 31): @Composable () -> Unit {
        val record = RecordViewModel(this, this)
        review = lazy {
            ReviewViewModel(this, ReviewTimeProvider {
                val start = localDayRange("2026-08-$today", "Asia/Hong_Kong").startMillis
                ReviewTimeSnapshot(start + 43_200_000L, "Asia/Hong_Kong")
            }).also { viewModels.put("review", it) }
        }
        preferences = lazy { SettingsViewModel(this).also { viewModels.put("settings", it) } }
        val appearance = AppearanceViewModel(this)
        viewModels.put("record", record)
        viewModels.put("appearance", appearance)
        return { PerContextApp(record, review, preferences, appearance, ::startRecording) }
    }

    private val epoch = localDayRange("2026-08-31", "Asia/Hong_Kong").startMillis + 43_200_000L
    private val records = MutableStateFlow((1..recordCount).map { i ->
        VoiceRecord("layout_$i", epoch + i * 60_000L, 60_000L, "/synthetic/layout_$i.m4a", "AAC-LC/M4A",
            RecordStatus.RECORDED, TranscriptStatus.SUCCEEDED)
    })
    override val recordingSession = MutableStateFlow<RecordingSession>(RecordingSession.Idle)
    override val pendingSaves = MutableStateFlow(emptyList<PendingSave>())
    override suspend fun retryRecordingSave(recordId: String) = false
    override suspend fun saveRecordingCopy(recordId: String, destination: String) = false
    override val recordingInputLevel = MutableStateFlow(0f)
    override val state = MutableStateFlow(PlaybackState())
    val dailyContexts = MutableStateFlow(if (withContext) listOf(DailyContext(
        dayKey = "2026-08-31", zoneId = "Asia/Hong_Kong",
        content = DailyContextContent("合成回顾", "用于验证详情区域滚动和切页后状态保留的合成摘要。".repeat(15),
            List(4) { "合成主题 $it" }, emptyList(), emptyList(), emptyList(), emptyList()),
        structuredJson = "{}", providerId = "deepseek", model = "deepseek-v4-flash",
        status = DailyContextStatus.SUCCEEDED, inputFingerprint = "synthetic", sourceCount = 12,
        generatedAtMillis = epoch, updatedAtMillis = epoch,
    )) else emptyList())
    val windows = mutableListOf<Int>()
    override fun recentRecordings(limit: Int) = records.map {
        RecordingWindow(it.take(limit), it.size)
    }.also { windows += limit }

    fun extendHistory(count: Int) {
        val sample = records.value.first()
        records.value = List(count) { index ->
            sample.copy(id = "layout_${index + 1}", createdAtMillis = epoch - index * 60_000L)
        }
    }
    override suspend fun findRecording(recordId: String) = records.value.find { it.id == recordId }
    override suspend fun audioSize(record: VoiceRecord) = 1024L
    override suspend fun transcriptText(recordId: String) = "合成转写内容 $recordId"
    override fun dailyContext(dayKey: String) = dailyContexts.map { list -> list.find { it.dayKey == dayKey } }
    override fun contextDays(firstDay: String, endExclusive: String) = dailyContexts.map { list ->
        list.map { it.dayKey }.filter { it >= firstDay && it < endExclusive }
    }
    override fun recordingsByDay(range: LocalDateRange) =
        records.map { list ->
            list.filter { it.createdAtMillis in range.startMillis until range.endExclusiveMillis }.groupBy(
                { dayKeyAt(it.createdAtMillis, range.zone.id) },
                { RecordingSummary(it.id, it.createdAtMillis, it.durationMillis, it.transcriptStatus) },
            )
        }
    override val providerPresets = LlmProviderPresets.all
    override val providerSettings = MutableStateFlow(LlmSettings(hasApiKey = true))
    override val settings = MutableStateFlow(AppearanceSettings())
    val reviewRequests = mutableListOf<String>()
    val cancelRequests = mutableListOf<String>()
    val transcriptionRequests = mutableListOf<String>()
    val playRequests = mutableListOf<String>()
    var stopRequests = 0
    var startRequests = 0
    fun setFirstStatus(status: TranscriptStatus) {
        records.value = records.value.mapIndexed { index, record ->
            if (index == 0) record.copy(transcriptStatus = status) else record
        }
    }
    override fun startRecording() { startRequests++ }
    override fun stopRecording() { stopRequests++ }
    override suspend fun isTranscriptionAvailable() = true
    override suspend fun requestTranscription(recordId: String): Boolean {
        transcriptionRequests += recordId
        setFirstStatus(TranscriptStatus.QUEUED)
        return true
    }
    override suspend fun cancelTranscription(recordId: String): Boolean {
        cancelRequests += recordId
        return true
    }
    override suspend fun deleteRecording(recordId: String) = RecordingDeletion.NOT_FOUND
    override fun toggle(record: VoiceRecord) {
        playRequests += record.id
        state.value = PlaybackState(recordId = record.id, isPlaying = true)
    }
    override fun seekTo(recordId: String, fraction: Float) = Unit
    override fun stop(recordId: String) {
        if (state.value.recordId == recordId) state.value = PlaybackState()
    }
    override fun release() = Unit
    override suspend fun previousDailyContext(dayKey: String) = null
    override suspend fun cancelWaiting(dayKey: String, requestId: String) = false

    override suspend fun requestDailyContext(
        dayKey: String,
        zoneId: String,
        approval: DailyContextApproval,
    ): DailyContextRequestResult {
        reviewRequests += dayKey
        return DailyContextRequestResult.QUEUED
    }
    override suspend fun saveProviderSettings(providerId: String, apiKey: String?, baseUrl: String, model: String) = Unit
    override suspend fun providerApiKey(providerId: String): String? = null
    override suspend fun clearProviderApiKey(providerId: String) = Unit
    override suspend fun setTheme(theme: AppTheme) { settings.value = settings.value.copy(theme = theme) }
    override suspend fun setMode(mode: ThemeMode) { settings.value = settings.value.copy(mode = mode) }
}
