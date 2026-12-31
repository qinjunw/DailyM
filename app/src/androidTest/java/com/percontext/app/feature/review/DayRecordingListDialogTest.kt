package com.percontext.app.feature.review

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.percontext.app.core.media.PlaybackState
import com.percontext.app.domain.model.RecordingSummary
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.ui.theme.PerContextTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DayRecordingListDialogTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val playback = MutableStateFlow(PlaybackState())
    private val stopped = mutableListOf<String>()

    @Test
    fun closingWhileAnotherRecordingLoadsStopsTheOneStillPlaying() {
        val release = CompletableDeferred<Unit>()
        var loading = false
        showDialog { id ->
            if (id == "b") {
                loading = true
                release.await()
            }
            true
        }

        play("a")
        play("b")
        composeRule.runOnIdle { assertTrue(loading) }
        close()
        release.complete(Unit)

        composeRule.runOnIdle {
            assertEquals(listOf("a"), stopped)
            assertEquals(PlaybackState(), playback.value)
        }
    }

    @Test
    fun aSlowLookupCannotReplaceTheLatestSelection() {
        val release = CompletableDeferred<Unit>()
        var loading = false
        showDialog { id ->
            if (id == "a") {
                loading = true
                release.await()
            }
            true
        }

        play("a")
        composeRule.runOnIdle { assertTrue(loading) }
        play("b")
        release.complete(Unit)

        composeRule.runOnIdle { assertEquals("b", playback.value.recordId) }
    }

    @Test
    fun failedReplacementStillStopsTheOriginalRecordingOnClose() {
        showDialog { it == "a" }

        play("a")
        play("b")
        close()

        composeRule.runOnIdle {
            assertEquals(listOf("a"), stopped)
            assertEquals(PlaybackState(), playback.value)
        }
    }

    @Test
    fun failedLookupDoesNotClaimAudioStartedOutsideTheDialog() {
        val original = PlaybackState(recordId = "a", isPlaying = true)
        playback.value = original
        showDialog { false }

        play("a")
        close()

        composeRule.runOnIdle {
            assertTrue(stopped.isEmpty())
            assertEquals(original, playback.value)
        }
    }

    private fun showDialog(find: suspend (String) -> Boolean) {
        val visible = mutableStateOf(true)
        val recordings = listOf("a", "b").map {
            RecordingSummary(it, 0L, 1_000L, TranscriptStatus.NOT_REQUESTED)
        }
        val actions = DayRecordingActions(
            playback = playback,
            toggle = { id ->
                val found = find(id)
                if (found) playback.value = PlaybackState(recordId = id, isPlaying = true)
                found
            },
            stop = { id ->
                stopped += id
                if (playback.value.recordId == id) playback.value = PlaybackState()
            },
        )
        composeRule.setContent {
            PerContextTheme {
                if (visible.value) {
                    DayRecordingListDialog("1970-01-01", recordings, "UTC", actions) { visible.value = false }
                }
            }
        }
    }

    private fun play(id: String) {
        composeRule.onNodeWithTag("day_play_$id").performScrollTo().performClick()
    }

    private fun close() {
        composeRule.onNodeWithContentDescription("关闭当天录音").performClick()
        composeRule.onNodeWithTag("day_recordings_dialog").assertDoesNotExist()
    }
}
