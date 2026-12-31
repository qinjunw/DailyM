package com.percontext.app.data.provider

import com.percontext.app.core.media.PcmAudioDecoder
import com.percontext.app.core.media.PcmDecodeResult
import com.percontext.app.domain.asr.NoSpeechRecognizedException
import com.percontext.app.domain.asr.TranscriptResult
import com.percontext.app.domain.asr.TranscriptSegment
import com.percontext.app.domain.recording.RecordingSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
class SenseVoiceAsrProviderUnitTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `successive recordings reuse one verified session until ten seconds after the last result`() = runTest {
        val sessions = mutableListOf<FakeRecognizerSession>()
        val modelStore = readyModelStore()
        var checks = 0
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(listOf(floatArrayOf(0.1f))),
            requireModelFiles = {
                checks++
                modelStore.requireReady()
            },
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory {
                assertEquals(sessions.size + 1, checks)
                FakeRecognizerSession(ArrayDeque(listOf(transcript("好", 0L), transcript("二", 0L))))
                    .also(sessions::add)
            },
            windowSampleCount = 4,
        )

        assertEquals("好", provider.transcribe("first").text)
        advanceTimeBy(6_000L)
        val second = provider.transcribe("second")
        assertEquals(1, checks)
        assertEquals(1, sessions.size)
        assertEquals("二", second.text)
        advanceTimeBy(9_999L)
        assertFalse(sessions.single().closed)
        advanceTimeBy(1L)
        runCurrent()
        assertTrue(sessions.single().closed)

        assertEquals("好", provider.transcribe("after timeout").text)
        assertEquals(2, checks)
        assertEquals(2, sessions.size)
    }

    @Test
    fun `digital silence needs neither the model files nor a recognizer`() = runTest {
        for (peak in listOf(0, 10, -10, 16, -16)) {
            val samples = FloatArray(24_000)
            samples[8_000] = peak / 32_768f
            val provider = SenseVoiceAsrProvider(
                audioDecoder = FakePcmAudioDecoder(listOf(samples)),
                requireModelFiles = { error("Unexpected model preparation") },
                recordingSession = MutableStateFlow(RecordingSession.Idle),
                dispatcher = UnconfinedTestDispatcher(testScheduler),
                sessionFactory = SenseVoiceRecognizerSessionFactory { error("Unexpected recognizer") },
                windowSampleCount = 480_000,
            )

            val error = runCatching { provider.transcribe("silent") }.exceptionOrNull()

            assertTrue("peak $peak, failure $error", error is NoSpeechRecognizedException)
        }
    }

    @Test
    fun `a read error before any audible samples does not prepare the model`() = runTest {
        val failure = IllegalStateException("media decode failed")
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(listOf(FloatArray(8)), failure = failure),
            requireModelFiles = { error("Unexpected model preparation") },
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory { error("Unexpected recognizer") },
            windowSampleCount = 4,
        )

        assertEquals(failure, runCatching { provider.transcribe("unreadable") }.exceptionOrNull())
    }

    @Test
    fun `recording started during decoding defers the first audible window and marks processing once`() = runTest {
        val recording = MutableStateFlow<RecordingSession>(RecordingSession.Idle)
        val session = FakeRecognizerSession(ArrayDeque(listOf(transcript("好", 0L))))
        var checks = 0
        var started = 0
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(
                chunks = listOf(FloatArray(4), floatArrayOf(0.1f)),
                afterChunks = { recording.value = RecordingSession.Starting },
            ),
            requireModelFiles = {
                checks++
                readyModelStore().requireReady()
            },
            recordingSession = recording,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory { session },
            windowSampleCount = 4,
        )

        val job = async { provider.transcribe("speech") { started++ } }
        runCurrent()
        assertEquals(0, checks)
        assertEquals(0, started)
        assertFalse(job.isCompleted)
        recording.value = RecordingSession.Idle
        assertEquals("好", job.await().text)
        assertEquals(1, checks)
        assertEquals(1, started)
    }

    @Test
    fun `cancelling a full window waiting for recording releases the decoder before retry`() = runTest {
        val recording = MutableStateFlow<RecordingSession>(RecordingSession.Idle)
        val session = FakeRecognizerSession(ArrayDeque(listOf(transcript("好", 0L))))
        var entered = 0
        var exited = 0
        var processing = 0
        val decoder = object : PcmAudioDecoder {
            override suspend fun decodeMono16Khz(
                audioLocation: String,
                onSamples: suspend (FloatArray) -> Unit,
            ): PcmDecodeResult {
                if (++entered == 1) recording.value = RecordingSession.Starting
                try {
                    onSamples(FloatArray(4) { 0.1f })
                } finally {
                    exited++
                }
                return PcmDecodeResult(16_000, 1, 4L)
            }
        }
        val provider = SenseVoiceAsrProvider(
            audioDecoder = decoder,
            requireModelFiles = readyModelStore()::requireReady,
            recordingSession = recording,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory { session },
            windowSampleCount = 4,
        )

        val first = launch { provider.transcribe("record") { processing++ } }
        runCurrent()
        assertEquals(1, entered)
        assertEquals(0, exited)
        first.cancelAndJoin()
        assertEquals(1, exited)
        assertEquals(0, processing)
        assertTrue(session.receivedWindows.isEmpty())

        val retry = async { provider.transcribe("record") { processing++ } }
        runCurrent()
        assertEquals(1, entered)
        recording.value = RecordingSession.Idle
        assertEquals("好", retry.await().text)
        assertEquals(2, exited)
        assertEquals(1, processing)
        assertEquals(1, session.receivedWindows.size)
    }

    @Test
    fun `near silence skips a cached recognizer and closes it on the no speech result`() = runTest {
        val samples = FloatArray(8) { 0.1f }
        val session = FakeRecognizerSession(ArrayDeque(listOf(transcript("好", 0L), transcript("嗯。", 0L))))
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(listOf(samples)),
            requireModelFiles = readyModelStore()::requireReady,
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory { session },
            windowSampleCount = 8,
        )

        assertEquals("好", provider.transcribe("voice").text)
        samples.fill(10 / 32_768f)
        val failure = runCatching { provider.transcribe("quiet") }.exceptionOrNull()

        assertTrue(failure is NoSpeechRecognizedException)
        assertEquals(1, session.receivedWindows.size)
        assertTrue(session.closed)
    }

    @Test
    fun `quiet speech after a silent window keeps its text and original timestamps`() = runTest {
        val session = FakeRecognizerSession(
            ArrayDeque(listOf(transcript("嗯嗯。", 2L), transcript("好", 3L))),
        )
        val speech = FloatArray(17)
        speech[15] = -17 / 32_768f
        speech[16] = 17 / 32_768f
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(listOf(FloatArray(16), speech)),
            requireModelFiles = readyModelStore()::requireReady,
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory { session },
            windowSampleCount = 16,
        )

        var started = 0
        val result = provider.transcribe("quiet") { started++ }
        assertEquals(1, started)

        assertEquals("嗯嗯。\n好", result.text)
        assertEquals(listOf(3L, 5L), result.segments.map { it.startMillis })
        assertEquals(listOf(16, 1), session.receivedWindows.map { it.size })
    }

    @Test
    fun `queued recordings share one session and release it on memory pressure`() = runTest {
        val release = CompletableDeferred<Unit>()
        val sessions = mutableListOf<FakeRecognizerSession>()
        val modelStore = readyModelStore()
        var checks = 0
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(listOf(FloatArray(4) { 0.1f }), afterChunks = { release.await() }),
            requireModelFiles = {
                checks++
                modelStore.requireReady()
            },
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory {
                assertEquals(sessions.size + 1, checks)
                FakeRecognizerSession(ArrayDeque(listOf(transcript("好", 0L), transcript("OK", 1L))))
                    .also(sessions::add)
            },
            windowSampleCount = 4,
        )

        val first = async { provider.transcribe("first") }
        val second = async { provider.transcribe("second") }
        runCurrent()
        assertEquals(1, sessions.single().receivedWindows.size)
        release.complete(Unit)
        assertEquals("好", first.await().text)
        assertEquals("OK", second.await().text)
        assertEquals(1, checks)
        assertEquals(1, sessions.size)
        assertEquals(2, sessions.single().receivedWindows.size)
        provider.releaseIdleSession()
        runCurrent()
        assertTrue(sessions.single().closed)

        assertEquals("好", provider.transcribe("after idle").text)
        assertEquals(2, checks)
        assertEquals(2, sessions.size)
        provider.releaseIdleSession()
        runCurrent()
        assertTrue(sessions.last().closed)
    }

    @Test
    fun `provider reuses one session and bounds every recognition window`() = runTest {
        val session = FakeRecognizerSession(
            results = ArrayDeque(
                listOf(
                    transcript("第一段", 10L),
                    transcript("第二段", 20L),
                ),
            ),
        )
        var sessionCount = 0
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(
                chunks = listOf(
                    FloatArray(7) { it.toFloat() },
                    FloatArray(13) { (it + 7).toFloat() },
                ),
            ),
            requireModelFiles = readyModelStore()::requireReady,
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory {
                sessionCount += 1
                session
            },
            windowSampleCount = 16,
        )

        val result = provider.transcribe(temporaryFolder.newFile("record.m4a").absolutePath)

        assertEquals(1, sessionCount)
        assertEquals(listOf(16, 4), session.receivedWindows.map(FloatArray::size))
        assertEquals("第一段\n第二段", result.text)
        assertEquals(listOf(10L, 21L), result.segments.map { it.startMillis })
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(session.closed)
    }

    @Test
    fun `provider closes session when a window fails`() = runTest {
        val session = FakeRecognizerSession(
            results = ArrayDeque(listOf(transcript("unused", 0L))),
            failure = IllegalStateException("native decode failed"),
        )
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(listOf(FloatArray(4) { 0.1f })),
            requireModelFiles = readyModelStore()::requireReady,
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory { session },
            windowSampleCount = 4,
        )

        val result = runCatching {
            provider.transcribe(temporaryFolder.newFile("failure.m4a").absolutePath)
        }

        assertEquals(1, session.receivedWindows.size)
        assertTrue(result.isFailure)
        assertTrue(session.closed)
    }

    @Test
    fun `provider closes session when decoder fails`() = runTest {
        val session = FakeRecognizerSession(
            results = ArrayDeque(listOf(transcript("unused", 0L))),
        )
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(
                chunks = listOf(FloatArray(4) { 0.1f }),
                failure = IllegalStateException("media decode failed"),
            ),
            requireModelFiles = readyModelStore()::requireReady,
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory { session },
            windowSampleCount = 4,
        )

        val result = runCatching {
            provider.transcribe(temporaryFolder.newFile("decoder-failure.m4a").absolutePath)
        }

        assertTrue(result.isFailure)
        assertTrue(session.closed)
    }

    @Test
    fun `provider closes session when transcription is cancelled`() = runTest {
        val decoderBlocked = CompletableDeferred<Unit>()
        val session = FakeRecognizerSession(
            results = ArrayDeque(listOf(transcript("第一段", 0L))),
        )
        val provider = SenseVoiceAsrProvider(
            audioDecoder = FakePcmAudioDecoder(
                chunks = listOf(FloatArray(4) { 0.1f }),
                afterChunks = {
                    decoderBlocked.complete(Unit)
                    awaitCancellation()
                },
            ),
            requireModelFiles = readyModelStore()::requireReady,
            recordingSession = MutableStateFlow(RecordingSession.Idle),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            sessionFactory = SenseVoiceRecognizerSessionFactory { session },
            windowSampleCount = 4,
        )

        val request = launch {
            provider.transcribe(temporaryFolder.newFile("cancelled.m4a").absolutePath)
        }
        decoderBlocked.await()
        request.cancelAndJoin()

        assertTrue(session.closed)
    }

    private fun readyModelStore(): SenseVoiceModelStore {
        val directory = temporaryFolder.newFolder()
        directory.resolve("model.int8.onnx").writeBytes(byteArrayOf(1))
        directory.resolve("tokens.txt").writeBytes(byteArrayOf(1))
        return SenseVoiceModelStore(directory)
    }

    private fun transcript(text: String, startMillis: Long) = TranscriptResult(
        text = text,
        language = "zh",
        segments = listOf(
            TranscriptSegment(startMillis, startMillis + 1L, text),
        ),
        provider = "sherpa-onnx",
        model = "sensevoice-int8-2024-07-17",
    )
}

private class FakePcmAudioDecoder(
    private val chunks: List<FloatArray>,
    private val failure: Throwable? = null,
    private val afterChunks: suspend () -> Unit = {},
) : PcmAudioDecoder {
    override suspend fun decodeMono16Khz(
        audioLocation: String,
        onSamples: suspend (FloatArray) -> Unit,
    ): PcmDecodeResult {
        chunks.forEach { onSamples(it) }
        failure?.let { throw it }
        afterChunks()
        return PcmDecodeResult(
            sourceSampleRate = PcmDecodeResult.TARGET_SAMPLE_RATE,
            sourceChannelCount = 1,
            outputSampleCount = chunks.sumOf { it.size.toLong() },
        )
    }
}

private class FakeRecognizerSession(
    private val results: ArrayDeque<TranscriptResult>,
    private val failure: Throwable? = null,
) : SenseVoiceRecognizerSession {
    val receivedWindows = mutableListOf<FloatArray>()
    var closed = false

    override fun transcribeWindow(samples: FloatArray): TranscriptResult {
        check(!closed)
        receivedWindows += samples
        failure?.let { throw it }
        return results.removeFirst()
    }

    override fun close() {
        check(!closed)
        closed = true
    }
}
