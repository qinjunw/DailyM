package com.percontext.app.feature.record

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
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
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.PendingSave
import com.percontext.app.domain.recording.RecordingFeatureGateway
import com.percontext.app.domain.recording.RecordingSession
import com.percontext.app.feature.app.LayoutFixture
import com.percontext.app.ui.theme.PerContextTheme
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RecordScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun emptyScreenKeepsRecordActionProminent() {
        var settingsOpened = false
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                    onOpenSettings = { settingsOpened = true },
                )
            }
        }

        composeRule.onNodeWithContentDescription("开始录音").assertIsDisplayed()
        composeRule.onNodeWithText("最近记录").assertIsDisplayed()
        composeRule.onNodeWithText("还没有记录").assertIsDisplayed()
        composeRule.onNodeWithText("本地保存").assertDoesNotExist()
        composeRule.onNodeWithText("PerContext").assertDoesNotExist()
        composeRule.onNodeWithText("把想法留在当下").assertDoesNotExist()
        composeRule.onNodeWithText("喵记").assertDoesNotExist()
        composeRule.onNodeWithText("DailyM").assertDoesNotExist()
        composeRule.onNodeWithTag("daily_header").assertHeightIsEqualTo(48.dp)
        composeRule.onNodeWithContentDescription("打开设置").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertTrue(settingsOpened) }
    }

    @Test
    fun pendingSaveShowsRetryEvenWithNoSavedRecord() {
        var retried: String? = null
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(
                        pendingSaves = listOf(PendingSave("record_1", "content://media/1", 1L, 1_500L)),
                    ),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                    onRetrySave = { retried = it },
                )
            }
        }

        composeRule.onNodeWithText("还没有记录").assertDoesNotExist()
        composeRule.onNodeWithText("系统可能清理未发布的录音", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("重试保存").performScrollTo().assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertTrue(retried == "record_1") }
    }

    @Test
    fun pickerCancellationDoesNothingAndCopyUsesTheSelectedIdEvenIfTheListChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val registry = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this
            var request = 0
            lateinit var intent: Intent

            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                request = requestCode
                intent = contract.createIntent(context, input)
            }
        }
        val original = PendingSave("record_1", "content://media/1", 1L, 1_500L)
        val fixture = LayoutFixture(withContext = false).apply { pendingSaves.value = listOf(original) }
        val copies = mutableListOf<Pair<String, String>>()
        val gateway = object : RecordingFeatureGateway by fixture {
            override suspend fun saveRecordingCopy(recordId: String, destination: String): Boolean {
                copies += recordId to destination
                return true
            }
        }
        val store = ViewModelStore()
        try {
            val viewModel = RecordViewModel(gateway, fixture)
            composeRule.runOnUiThread { store.put("record", viewModel) }
            composeRule.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                    PerContextTheme { RecordRoute(viewModel, onStartRecording = {}) }
                }
            }
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodesWithText("另存一份").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("另存一份").performScrollTo().performClick()
            composeRule.runOnIdle {
                assertEquals(Intent.ACTION_CREATE_DOCUMENT, registry.intent.action)
                assertEquals("audio/mp4", registry.intent.type)
                assertTrue(registry.intent.getStringExtra(Intent.EXTRA_TITLE)?.endsWith(".m4a") == true)
                registry.dispatchResult(registry.request, Activity.RESULT_CANCELED, null)
            }
            composeRule.onNodeWithText("另存一份").performClick()
            composeRule.runOnIdle {
                assertTrue(copies.isEmpty())
                fixture.pendingSaves.value = listOf(original.copy(recordId = "record_2"), original)
            }
            val destination = "content://documents/copy.m4a"
            composeRule.runOnIdle {
                val result = Intent().setData(Uri.parse(destination))
                registry.dispatchResult(registry.request, Activity.RESULT_OK, result)
            }
            composeRule.runOnIdle { assertEquals(listOf("record_1" to destination), copies) }
        } finally {
            composeRule.runOnUiThread { store.clear() }
        }
    }

    @Test
    fun startingCanBeStoppedAndSavingRejectsNewTaps() {
        var stops = 0
        var screenState by mutableStateOf(
            RecordUiState(recordingSession = RecordingSession.Starting),
        )
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = screenState,
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = { stops++ },
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithText("准备中").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("停止录音").performClick()
        composeRule.runOnIdle { assertEquals(1, stops) }

        composeRule.runOnIdle {
            screenState = RecordUiState(recordingSession = RecordingSession.Stopping)
        }

        composeRule.onNodeWithText("保存中").assertIsDisplayed()
        composeRule.onNodeWithTag("recording_action_button").assertIsNotEnabled()
    }

    @Test
    fun recordingStateShowsRippleIndicator() {
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(
                        recordingSession = RecordingSession.Recording(
                            startedAtMillis = System.currentTimeMillis(),
                        ),
                    ),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithTag("recording_ripple").assertIsDisplayed()
    }

    @Test
    fun deleteActionDelegatesToConfirmationOwner() {
        var deleteRequested = false
        val record = VoiceRecord(
            id = "record_1",
            createdAtMillis = 10L,
            durationMillis = 1_000L,
            audioLocation = "/recordings/record_1.m4a",
            audioCodec = "AAC-LC/M4A",
            status = RecordStatus.RECORDED,
        )
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(records = listOf(record)),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = { deleteRequested = true },
                )
            }
        }

        composeRule.onNodeWithContentDescription("删除录音").performClick()

        composeRule.runOnIdle { assertTrue(deleteRequested) }
    }

    @Test
    fun deletingARecordingExplainsWhatHappensToItsTranscriptAndExistingReviews() {
        var dismissed = false
        var deleted = false
        composeRule.setContent {
            PerContextTheme {
                DeleteRecordingDialog(
                    record = record(1),
                    onConfirm = { deleted = true },
                    onDismiss = { dismissed = true },
                )
            }
        }
        composeRule.onNodeWithText("录音和本地转写", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("来源关联", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("已有回顾的正文不会自动更改", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("取消").performClick()
        composeRule.runOnIdle { assertTrue(dismissed && !deleted) }
    }

    @Test
    fun onlyRecentRecordsOwnVerticalScrolling() {
        val records = (1..8).map { index ->
            VoiceRecord(
                id = "record_$index",
                createdAtMillis = index.toLong(),
                durationMillis = 1_000L,
                audioLocation = "/recordings/record_$index.m4a",
                audioCodec = "AAC-LC/M4A",
                status = RecordStatus.RECORDED,
            )
        }
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(records = records),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithTag("recording_controls").assertIsDisplayed()
        composeRule.onNodeWithTag("recording_controls").assert(!hasScrollAction())
        composeRule.onNodeWithTag("recent_records_list").assert(hasScrollAction())
        composeRule.onNodeWithTag("recent_records_list").performTouchInput { swipeUp() }
        composeRule.onNodeWithTag("recording_controls").assertIsDisplayed()
    }

    @Test
    fun newRecordReturnsRecentRecordsToTheTop() {
        val records = (1..12).map(::record)
        var screenState by mutableStateOf(RecordUiState(records = records))
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = screenState,
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }
        composeRule.onNodeWithTag("recent_records_list").performScrollToNode(
            hasTestTag("recording_card_record_12"),
        )

        composeRule.runOnIdle {
            screenState = RecordUiState(records = listOf(record(99)) + records)
        }

        composeRule.onNodeWithTag("recording_card_record_99").assertIsDisplayed()
    }

    @Test
    fun recordCardShowsDurationAndFileSize() {
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(
                        records = listOf(record(1)),
                    ),
                    loadAudioSize = { 1_536L },
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithText("时长 00:01").assertIsDisplayed()
        composeRule.onNodeWithText("1.5 KB").assertIsDisplayed()
    }

    @Test
    fun localDayHeadersSeparateRecordingsAcrossMidnightAndKeepSecondsVisible() {
        val midnight = LocalDateTime.of(2026, 8, 31, 0, 0)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val records = listOf(
            record(3).copy(createdAtMillis = midnight + 2_000L),
            record(2).copy(createdAtMillis = midnight + 1_000L),
            record(1).copy(createdAtMillis = midnight - 1_000L),
        )
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(records = records),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onAllNodesWithText("2026年8月31日").assertCountEquals(1)
        composeRule.onNodeWithText("00:00:02").assertIsDisplayed()
        val list = composeRule.onNodeWithTag("recent_records_list")
        list.performScrollToNode(hasText("00:00:01"))
        composeRule.onNodeWithText("00:00:01").assertIsDisplayed()
        list.performScrollToNode(hasText("2026年8月30日"))
        composeRule.onNodeWithText("2026年8月30日").assertIsDisplayed()
        list.performScrollToNode(hasText("23:59:59"))
        composeRule.onNodeWithText("23:59:59").assertIsDisplayed()
    }

    @Test
    fun transcribeActionDelegatesSelectedRecord() {
        val record = record(1)
        var requestedRecord: VoiceRecord? = null
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(records = listOf(record)),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = { requestedRecord = it },
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("播放").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("转写录音").assertIsDisplayed().performClick()
        composeRule.onNodeWithContentDescription("删除录音").assertIsDisplayed()

        composeRule.runOnIdle { assertTrue(requestedRecord == record) }
    }

    @Test
    fun successfulTranscriptOpensFromItsCardAndClosesBackToTimeline() {
        var transcriptionRequested = false
        val opened = mutableListOf<String>()
        val transcript = "今天下午三点讨论本地语音转文字。"
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(
                        records = listOf(
                            record(1).copy(
                                transcriptStatus = TranscriptStatus.SUCCEEDED,
                            ),
                        ),
                    ),
                    loadTranscript = { id ->
                        opened += id
                        transcript
                    },
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = { transcriptionRequested = true },
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithText(transcript).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("转写录音").assertDoesNotExist()
        composeRule.runOnIdle { assertTrue(opened.isEmpty()) }
        composeRule.onNodeWithText("查看转写").assertIsDisplayed().performClick()

        composeRule.onNodeWithText("转写内容").assertIsDisplayed()
        composeRule.onNodeWithText(transcript).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("关闭转写内容").performClick()
        composeRule.onNodeWithText(transcript).assertDoesNotExist()
        composeRule.onNodeWithTag("recording_card_record_1").assertIsDisplayed()
        composeRule.runOnIdle {
            assertTrue(!transcriptionRequested)
            assertEquals(listOf("record_1"), opened)
        }
    }

    @Test
    fun successfulTranscriptClosesWhenBackdropIsTapped() {
        val transcript = "点击浮层外区域后关闭。"
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(
                        records = listOf(
                            record(1).copy(
                                transcriptStatus = TranscriptStatus.SUCCEEDED,
                            ),
                        ),
                    ),
                    loadTranscript = { transcript },
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithTag("recording_card_record_1").performClick()
        composeRule.onNodeWithText(transcript).assertIsDisplayed()

        composeRule.onNodeWithTag("transcript_backdrop").performTouchInput {
            click(Offset(1f, 1f))
        }

        composeRule.onNodeWithText(transcript).assertDoesNotExist()
        composeRule.onNodeWithTag("recording_card_record_1").assertIsDisplayed()
    }

    @Test
    fun longTranscriptScrollsInsideItsOverlay() {
        val longTranscript = List(80) { index -> "第${index + 1}段转写内容。" }.joinToString("\n")
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(
                        records = listOf(
                            record(1).copy(
                                transcriptStatus = TranscriptStatus.SUCCEEDED,
                            ),
                        ),
                    ),
                    loadTranscript = { longTranscript },
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithTag("recording_card_record_1").performClick()

        composeRule.onNodeWithTag("transcript_content").assert(hasScrollAction())
        composeRule.onNodeWithTag("transcript_dialog").assertIsDisplayed()
    }

    @Test
    fun playbackButtonDoesNotOpenSuccessfulTranscript() {
        var playbackRequested = false
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(
                        records = listOf(
                            record(1).copy(
                                transcriptStatus = TranscriptStatus.SUCCEEDED,
                            ),
                        ),
                    ),
                    loadTranscript = { "已完成的转写。" },
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = { playbackRequested = true },
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription("播放").performClick()

        composeRule.onNodeWithText("转写内容").assertDoesNotExist()
        composeRule.runOnIdle { assertTrue(playbackRequested) }
    }

    @Test
    fun queuedAndProcessingRecordingsShowTheirStateAndCancelById() {
        var current by mutableStateOf(record(1).copy(transcriptStatus = TranscriptStatus.QUEUED))
        val cancelled = mutableListOf<String>()
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(records = listOf(current)),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = { error("Running work cannot be requeued") },
                    onCancelTranscription = { cancelled += it },
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithText("等待转写").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("取消转写").performClick()
        composeRule.runOnIdle {
            current = record(2).copy(transcriptStatus = TranscriptStatus.PROCESSING)
        }
        composeRule.onNodeWithText("等待转写").assertDoesNotExist()
        composeRule.onNodeWithText("正在转写").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("取消转写").performClick()
        composeRule.runOnIdle { assertEquals(listOf("record_1", "record_2"), cancelled) }
    }

    @Test
    fun failedAndSilentRecordingsCanBeRetriedWithoutHidingRecordingMetadata() {
        var current by mutableStateOf(record(1).copy(transcriptStatus = TranscriptStatus.FAILED))
        val retried = mutableListOf<VoiceRecord>()
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(records = listOf(current)),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = { retried += it },
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithText("时长 00:01").assertIsDisplayed()
        composeRule.onNodeWithText("大小未知").assertIsDisplayed()
        composeRule.onNodeWithText("转写失败").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("重试转写").performClick()
        composeRule.runOnIdle {
            current = record(2).copy(transcriptStatus = TranscriptStatus.NO_SPEECH)
        }
        composeRule.onNodeWithText("未识别到有效语音").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("重试转写").performClick()
        composeRule.runOnIdle { assertEquals(listOf("record_1", "record_2"), retried.map { it.id }) }
    }

    @Test
    fun corruptedRecoveryIsExplicitlyLabeled() {
        composeRule.setContent {
            PerContextTheme {
                RecordScreen(
                    state = RecordUiState(
                        records = listOf(record(1).copy(status = RecordStatus.CORRUPTED)),
                    ),
                    snackbarHostState = SnackbarHostState(),
                    onStartRecording = {},
                    onStopRecording = {},
                    onTogglePlayback = {},
                    onSeekPlayback = { _, _ -> },
                    onRequestTranscription = {},
                    onRequestDelete = {},
                )
            }
        }

        composeRule.onNodeWithText("文件可能损坏").assertIsDisplayed()
        composeRule.onNodeWithText("时长 00:01").assertIsDisplayed()
        composeRule.onNodeWithText("大小未知").assertIsDisplayed()
    }

    private fun record(index: Int) = VoiceRecord(
        id = "record_$index",
        createdAtMillis = index.toLong(),
        durationMillis = 1_000L,
        audioLocation = "/recordings/record_$index.m4a",
        audioCodec = "AAC-LC/M4A",
        status = RecordStatus.RECORDED,
    )
}
