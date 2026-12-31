package com.percontext.app.domain.asr

import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.RecordingDeletion
import com.percontext.app.domain.recording.RecordingSession
import com.percontext.app.domain.repository.TranscriptRepository
import com.percontext.app.domain.repository.VoiceRecordRepository
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranscribeRecordUseCaseTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `a single letter or number in any script is enough`() {
        for (text in listOf("好", "𠀀", "1", "９", "OK", "嗯。", "안녕")) {
            assertTrue(text, hasValidTranscriptText(text))
        }
        for (text in listOf(null, "", "。", "  \n", "…?!，。", "\u200B", "💬")) {
            assertTrue(text, !hasValidTranscriptText(text))
        }
    }

    @Test
    fun `blank and punctuation results never create a successful transcript`() = runTest {
        val audioFile = temporaryFolder.newFile("quiet.m4a")
        for (text in listOf("。", "  \n", "…?!，。")) {
            val transcripts = FakeTranscriptRepository()
            val useCase = TranscribeRecordUseCase(
                FakeVoiceRecordRepository(record(audioFile)),
                transcripts,
                provider { transcriptResult().copy(text = text) },
            )

            val error = runCatching { useCase(TranscriptionRequest("record_1", "job")) }.exceptionOrNull()

            assertTrue(error is NoSpeechRecognizedException)
            assertEquals(null, transcripts.savedResult)
            assertEquals(TranscriptStatus.NO_SPEECH, transcripts.statuses.last())
            assertTrue(audioFile.exists())
        }
    }

    @Test
    fun `record read failure returns the job to a retryable state`() = runTest {
        val transcripts = FakeTranscriptRepository()
        val records = object : VoiceRecordRepository by FakeVoiceRecordRepository(null) {
            override suspend fun findById(id: String): VoiceRecord = error("read failed")
        }
        val useCase = TranscribeRecordUseCase(records, transcripts, provider { transcriptResult() })

        assertTrue(runCatching { useCase(TranscriptionRequest("record_1", "job")) }.isFailure)
        assertEquals(listOf(TranscriptStatus.FAILED), transcripts.statuses)
    }

    @Test
    fun `a restarted worker returns to queued while waiting for a session`() = runTest {
        val transcripts = FakeTranscriptRepository()
        val recording = MutableStateFlow<RecordingSession>(RecordingSession.Recording(10L))
        val previous = record(temporaryFolder.newFile("restarted.m4a")).copy(
            transcriptStatus = TranscriptStatus.PROCESSING,
        )
        val useCase = TranscribeRecordUseCase(
            FakeVoiceRecordRepository(previous),
            transcripts,
            SingleSessionAsrProvider(recording, { AutoCloseable {} }, backgroundScope) { _, acquire ->
                acquire()
                transcriptResult()
            },
        )

        val request = launch { useCase(TranscriptionRequest("record_1", "job")) }
        yield()
        assertEquals(listOf(TranscriptStatus.QUEUED), transcripts.statuses)
        request.cancelAndJoin()
        assertEquals(TranscriptStatus.NOT_REQUESTED, transcripts.statuses.last())
        assertEquals(null, transcripts.savedResult)
    }

    @Test
    fun `request stays queued until recording stops`() = runTest {
        val transcripts = FakeTranscriptRepository()
        val recording = MutableStateFlow<RecordingSession>(RecordingSession.Starting)
        val useCase = TranscribeRecordUseCase(
            FakeVoiceRecordRepository(record(temporaryFolder.newFile("queued.m4a"))),
            transcripts,
            SingleSessionAsrProvider(recording, { AutoCloseable {} }, backgroundScope) { _, acquire ->
                acquire()
                transcriptResult()
            },
        )

        val request = launch { useCase(TranscriptionRequest("record_1", "job")) }
        yield()
        assertTrue(transcripts.statuses.isEmpty())
        recording.value = RecordingSession.Idle
        request.join()
        assertEquals(listOf(TranscriptStatus.PROCESSING), transcripts.statuses)
    }

    @Test
    fun `successful transcription moves from processing to persisted success`() = runTest {
        val audioFile = temporaryFolder.newFile("record.m4a")
        val transcriptRepository = FakeTranscriptRepository()
        val expected = transcriptResult()
        val useCase = TranscribeRecordUseCase(
            voiceRecordRepository = FakeVoiceRecordRepository(record(audioFile)),
            transcriptRepository = transcriptRepository,
            asrProvider = provider { expected },
        )

        useCase(TranscriptionRequest("record_1", "job"))

        assertEquals(listOf(TranscriptStatus.PROCESSING), transcriptRepository.statuses)
        assertEquals("record_1", transcriptRepository.savedRecordId)
        assertEquals(expected, transcriptRepository.savedResult)
        assertTrue(audioFile.exists())
    }

    @Test
    fun `provider failure records failed status and keeps source audio`() = runTest {
        val audioFile = temporaryFolder.newFile("record.m4a")
        val transcriptRepository = FakeTranscriptRepository()
        val useCase = TranscribeRecordUseCase(
            voiceRecordRepository = FakeVoiceRecordRepository(record(audioFile)),
            transcriptRepository = transcriptRepository,
            asrProvider = provider { error("model unavailable") },
        )

        val result = runCatching { useCase(TranscriptionRequest("record_1", "job")) }

        assertTrue(result.isFailure)
        assertEquals(
            listOf(TranscriptStatus.PROCESSING, TranscriptStatus.FAILED),
            transcriptRepository.statuses,
        )
        assertTrue(audioFile.exists())
    }

    @Test
    fun `missing record fails before changing status`() = runTest {
        val transcriptRepository = FakeTranscriptRepository()
        val useCase = TranscribeRecordUseCase(
            voiceRecordRepository = FakeVoiceRecordRepository(null),
            transcriptRepository = transcriptRepository,
            asrProvider = provider { transcriptResult() },
        )

        val result = runCatching { useCase(TranscriptionRequest("missing", "job")) }

        assertTrue(result.isFailure)
        assertTrue(transcriptRepository.statuses.isEmpty())
    }

    @Test
    fun `cancellation returns status to not requested and keeps source audio`() = runTest {
        val audioFile = temporaryFolder.newFile("record.m4a")
        val transcriptRepository = FakeTranscriptRepository()
        val providerStarted = CompletableDeferred<Unit>()
        val useCase = TranscribeRecordUseCase(
            voiceRecordRepository = FakeVoiceRecordRepository(record(audioFile)),
            transcriptRepository = transcriptRepository,
            asrProvider = provider {
                providerStarted.complete(Unit)
                awaitCancellation()
            },
        )

        val request = launch { useCase(TranscriptionRequest("record_1", "job")) }
        providerStarted.await()
        request.cancelAndJoin()

        assertEquals(
            listOf(TranscriptStatus.PROCESSING, TranscriptStatus.NOT_REQUESTED),
            transcriptRepository.statuses,
        )
        assertTrue(audioFile.exists())
    }

    private fun provider(recognize: suspend () -> TranscriptResult) = AsrProvider { _, onReady ->
        onReady()
        recognize()
    }

    private fun record(audioFile: File) = VoiceRecord(
        id = "record_1",
        createdAtMillis = 1L,
        durationMillis = 2L,
        audioLocation = audioFile.absolutePath,
        audioCodec = "AAC-LC/M4A",
        status = RecordStatus.RECORDED,
    )
}

private fun transcriptResult() = TranscriptResult(
    text = "本地转写",
    language = "zh",
    segments = emptyList(),
    provider = "sherpa-onnx",
    model = "sensevoice-int8",
)

private class FakeVoiceRecordRepository(
    private val record: VoiceRecord?,
) : VoiceRecordRepository {

    override suspend fun add(record: VoiceRecord) = Unit

    override suspend fun findById(id: String): VoiceRecord? = record?.takeIf { it.id == id }

    override suspend fun delete(id: String) = RecordingDeletion.NOT_FOUND
}

private class FakeTranscriptRepository : TranscriptRepository {
    val statuses = mutableListOf<TranscriptStatus>()
    var savedRecordId: String? = null
    var savedResult: TranscriptResult? = null

    override suspend fun queueIfRequestable(request: TranscriptionRequest): Boolean = false

    override suspend fun cancelIfActive(recordId: String): Boolean = false

    override suspend fun setStatus(request: TranscriptionRequest, status: TranscriptStatus): Boolean {
        statuses += status
        return true
    }

    override suspend fun saveSuccessful(request: TranscriptionRequest, result: TranscriptResult) {
        savedRecordId = request.recordId
        savedResult = result
    }
}
