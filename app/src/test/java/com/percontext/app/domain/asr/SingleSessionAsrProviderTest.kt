package com.percontext.app.domain.asr

import com.percontext.app.domain.recording.RecordingSession
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SingleSessionAsrProviderTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `previous timeout and memory pressure cannot close a session during recognition`() = runTest {
        val release = CompletableDeferred<Unit>()
        var opens = 0
        var closes = 0
        val provider = SingleSessionAsrProvider(
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            idleScope = backgroundScope,
            openSession = {
                opens++
                AutoCloseable { closes++ }
            },
        ) { location, acquire ->
            acquire()
            if (location == "long") release.await()
            transcriptResult()
        }

        provider.transcribe("short")
        advanceTimeBy(9_900L)
        val next = async { provider.transcribe("long") }
        runCurrent()
        advanceTimeBy(12_000L)
        provider.releaseIdleSession()
        runCurrent()
        assertEquals(1, opens)
        assertEquals(0, closes)
        release.complete(Unit)

        assertEquals(transcriptResult(), next.await())
        runCurrent()
        assertEquals(1, closes)
        advanceTimeBy(10_001L)
        assertEquals(1, closes)
    }

    @Test
    fun `the previous session can be released before the next recording needs it`() = runTest {
        val recording = MutableStateFlow<RecordingSession>(RecordingSession.Idle)
        val audibleWindow = Channel<Unit>()
        var opens = 0
        var closes = 0
        val provider = SingleSessionAsrProvider(
            recordingSession = recording,
            idleScope = backgroundScope,
            openSession = {
                opens++
                AutoCloseable { closes++ }
            },
        ) { location, acquire ->
            if (location == "silent prefix") audibleWindow.receive()
            acquire()
            transcriptResult()
        }
        provider.transcribe("first")

        suspend fun checkRelease(trigger: () -> Unit) {
            val before = opens
            val next = async { provider.transcribe("silent prefix") }
            runCurrent()
            assertEquals(before, opens)
            assertEquals(before - 1, closes)
            trigger()
            runCurrent()
            assertEquals(before, closes)
            assertFalse(next.isCompleted)
            recording.value = RecordingSession.Idle
            audibleWindow.send(Unit)
            assertEquals(transcriptResult(), next.await())
            assertEquals(before + 1, opens)
        }

        checkRelease { advanceTimeBy(10_000L) }
        checkRelease { provider.releaseIdleSession() }
        checkRelease { recording.value = RecordingSession.Starting }
        advanceTimeBy(10_001L)
        assertEquals(opens, closes)
    }

    @Test
    fun `recording starts release an idle session before the next transcription`() = runTest {
        val recording = MutableStateFlow<RecordingSession>(RecordingSession.Idle)
        var opens = 0
        var closes = 0
        val provider = SingleSessionAsrProvider(
            recordingSession = recording,
            idleScope = backgroundScope,
            openSession = {
                opens++
                AutoCloseable { closes++ }
            },
        ) { _, acquire ->
            acquire()
            transcriptResult()
        }

        provider.transcribe("before")
        runCurrent()
        assertEquals(0, closes)
        recording.value = RecordingSession.Starting
        runCurrent()
        assertEquals(1, closes)

        val next = async { provider.transcribe("after") }
        runCurrent()
        assertEquals(1, opens)
        assertFalse(next.isCompleted)
        recording.value = RecordingSession.Idle
        assertEquals(transcriptResult(), next.await())
        assertEquals(2, opens)
    }

    @Test
    fun `a cancelled waiter never marks processing or keeps the session alive`() = runTest {
        val release = CompletableDeferred<Unit>()
        var closes = 0
        val started = mutableListOf<String>()
        val provider = SingleSessionAsrProvider(
            idleScope = backgroundScope,
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            openSession = { AutoCloseable { closes++ } },
        ) { _, acquire ->
            acquire()
            release.await()
            transcriptResult()
        }
        val first = async { provider.transcribe("first") { started += "first" } }
        val queued = async { provider.transcribe("queued") { started += "queued" } }
        runCurrent()

        queued.cancelAndJoin()
        assertEquals(listOf("first"), started)
        assertEquals(0, closes)
        release.complete(Unit)
        first.await()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(1, closes)
    }

    @Test
    fun `cancelling active recognition releases its session before starting the next job`() = runTest {
        val events = mutableListOf<String>()
        val provider = SingleSessionAsrProvider(
            idleScope = backgroundScope,
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            openSession = {
                events += "open"
                AutoCloseable { events += "close" }
            },
        ) { location, acquire ->
            acquire()
            if (location == "first") awaitCancellation()
            transcriptResult()
        }
        val first = async { provider.transcribe("first") { events += "first" } }
        val queued = async { provider.transcribe("second") { events += "second" } }
        runCurrent()
        assertEquals(listOf("open", "first"), events)

        first.cancelAndJoin()
        assertEquals(transcriptResult(), queued.await())
        assertEquals(listOf("open", "first", "close", "open", "second"), events)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(listOf("open", "first", "close", "open", "second", "close"), events)
    }

    @Test
    fun `failed recognition cannot contaminate a waiting recording`() = runTest {
        val release = CompletableDeferred<Unit>()
        var opens = 0
        var closes = 0
        val provider = SingleSessionAsrProvider(
            idleScope = backgroundScope,
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            openSession = {
                assertEquals(opens, closes)
                opens++
                AutoCloseable { closes++ }
            },
        ) { location, acquire ->
            acquire()
            release.await()
            if (location == "bad") error("decode failed")
            transcriptResult()
        }
        val bad = async { runCatching { provider.transcribe("bad") } }
        val queued = async { provider.transcribe("next") }
        runCurrent()
        release.complete(Unit)

        assertTrue(bad.await().isFailure)
        assertEquals(transcriptResult(), queued.await())
        assertEquals(2, opens)
        assertEquals(1, closes)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(2, closes)
    }

    @Test
    fun `recording that starts during model preparation defers processing and releases the session`() = runTest {
        val recording = MutableStateFlow<RecordingSession>(RecordingSession.Idle)
        var opens = 0
        var closes = 0
        var processing = false
        val provider = SingleSessionAsrProvider(
            idleScope = backgroundScope,
            recordingSession = recording,
            openSession = {
                if (++opens == 1) recording.value = RecordingSession.Starting
                AutoCloseable { closes++ }
            },
        ) { _, acquire ->
            acquire()
            transcriptResult()
        }

        val request = async { provider.transcribe("audio") { processing = true } }
        runCurrent()
        assertFalse(processing)
        assertEquals(1, closes)

        recording.value = RecordingSession.Idle
        assertEquals(transcriptResult(), request.await())
        assertTrue(processing)
        assertEquals(2, opens)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(2, closes)
    }

    @Test
    fun `two requests use at most one provider session`() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var calls = 0
        var activeSessions = 0
        var maximumActiveSessions = 0
        val provider = provider(
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            delegate = {
                calls += 1
                activeSessions += 1
                maximumActiveSessions = maxOf(maximumActiveSessions, activeSessions)
                if (calls == 1) {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
                activeSessions -= 1
                transcriptResult()
            },
        )

        val first = async {
            provider.transcribe(temporaryFolder.newFile("first.m4a").absolutePath)
        }
        firstStarted.await()
        val second = async {
            provider.transcribe(temporaryFolder.newFile("second.m4a").absolutePath)
        }
        runCurrent()

        assertEquals(1, calls)
        assertEquals(1, maximumActiveSessions)

        releaseFirst.complete(Unit)
        first.await()
        second.await()

        assertEquals(2, calls)
        assertEquals(1, maximumActiveSessions)
    }

    @Test
    fun `request waits until recording has fully stopped`() = runTest {
        val recordingSession = MutableStateFlow<RecordingSession>(
            RecordingSession.Recording(startedAtMillis = 1L),
        )
        val providerStarted = CompletableDeferred<Unit>()
        val provider = provider(recordingSession) {
            providerStarted.complete(Unit)
            transcriptResult()
        }

        val request = async {
            provider.transcribe(temporaryFolder.newFile("record.m4a").absolutePath)
        }
        runCurrent()
        assertFalse(providerStarted.isCompleted)

        recordingSession.value = RecordingSession.Stopping
        runCurrent()
        assertFalse(providerStarted.isCompleted)

        recordingSession.value = RecordingSession.Idle
        request.await()

        assertEquals(Unit, providerStarted.await())
    }

    @Test
    fun `queued request yields to recording before starting next session`() = runTest {
        val recordingSession = MutableStateFlow<RecordingSession>(RecordingSession.Idle)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var calls = 0
        val provider = provider(recordingSession) {
            calls += 1
            if (calls == 1) {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
            transcriptResult()
        }

        val first = async {
            provider.transcribe(temporaryFolder.newFile("first.m4a").absolutePath)
        }
        firstStarted.await()
        val second = async {
            provider.transcribe(temporaryFolder.newFile("second.m4a").absolutePath)
        }
        recordingSession.value = RecordingSession.Starting
        releaseFirst.complete(Unit)
        first.await()
        runCurrent()

        assertEquals(1, calls)

        recordingSession.value = RecordingSession.Idle
        second.await()

        assertEquals(2, calls)
    }

    private fun TestScope.provider(
        recordingSession: MutableStateFlow<RecordingSession>,
        delegate: suspend () -> TranscriptResult,
    ) = SingleSessionAsrProvider(
        idleScope = backgroundScope,
        recordingSession = recordingSession,
        openSession = { AutoCloseable {} },
        recognize = { _, acquire ->
            acquire()
            delegate()
        },
    )
}

private fun transcriptResult() = TranscriptResult(
    text = "本地转写",
    language = "zh",
    segments = emptyList(),
    provider = "sherpa-onnx",
    model = "sensevoice-int8",
)
