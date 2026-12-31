package com.percontext.app.core.media

import android.content.Context
import androidx.core.net.toUri
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.VoiceRecord
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioPlaybackControllerTest {
    @Test
    fun aSecondTapCanPauseWhileTheFirstMediaItemIsLoading() = runBlocking(Dispatchers.Main) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = File(context.cacheDir, "loading.m4a")
        val recording = VoiceRecord("a", 0L, 1_000L, source.toUri().toString(), "AAC-LC/M4A", RecordStatus.RECORDED)
        var instances = 0
        val player = AudioPlaybackController {
            instances++
            ExoPlayer.Builder(context).build()
        }
        try {
            assertEquals(0, instances)
            player.toggle(recording)
            assertTrue(player.state.value.isPlaying)
            player.toggle(recording)
            assertFalse(player.state.value.isPlaying)
            player.toggle(recording.copy(id = "b"))
            assertEquals("b", player.state.value.recordId)
            assertEquals(1, instances)
        } finally {
            player.release()
        }
    }

    @Test
    fun tappingTheSameRecordingAfterAReadErrorStartsAnotherAttempt() = runBlocking(Dispatchers.Main) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val missing = File(context.cacheDir, "missing-${UUID.randomUUID()}.m4a")
        val recording = VoiceRecord("a", 0L, 1_000L, missing.toUri().toString(), "AAC-LC/M4A", RecordStatus.RECORDED)
        val player = AudioPlaybackController(context)
        try {
            player.toggle(recording)
            withTimeout(10_000L) { player.state.first { it.error != null } }
            player.toggle(recording)
            assertNull(player.state.value.error)
            val retry = withTimeout(10_000L) { player.state.first { it.error != null } }
            assertEquals(recording.id, retry.recordId)
        } finally {
            player.release()
        }
    }
}
