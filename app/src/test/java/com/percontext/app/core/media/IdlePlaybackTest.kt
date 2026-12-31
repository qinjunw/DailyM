package com.percontext.app.core.media

import com.percontext.app.feature.record.MainDispatcherRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class IdlePlaybackTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `browsing and leaving the timeline never opens a player`() {
        val playback = AudioPlaybackController { error("No playback was requested") }

        assertEquals(PlaybackState(), playback.state.value)
        playback.seekTo("unplayed", 0.5f)
        playback.stop("unplayed")
        playback.release()
    }
}
