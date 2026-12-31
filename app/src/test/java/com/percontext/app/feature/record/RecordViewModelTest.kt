package com.percontext.app.feature.record

import com.percontext.app.core.media.PlaybackController
import com.percontext.app.core.media.PlaybackState
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.RecordingWindow
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.PendingSave
import com.percontext.app.domain.recording.RecordingDeletion
import com.percontext.app.domain.recording.RecordingFeatureGateway
import com.percontext.app.domain.recording.RecordingSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description

@OptIn(ExperimentalCoroutinesApi::class)
class RecordViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `requesting more records extends the visible window and stops at the last record`() = runTest {
        val gateway = FakeRecordingFeatureGateway().apply {
            records = List(64) { record().copy(id = "r$it") }
        }
        val viewModel = RecordViewModel(gateway, FakePlaybackController())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.collect { }
        }
        assertEquals(30, viewModel.uiState.value.records.size)
        assertEquals(64, viewModel.uiState.value.totalCount)
        viewModel.loadMore()
        assertEquals(60, viewModel.uiState.value.records.size)
        viewModel.loadMore()
        viewModel.loadMore()
        assertEquals(gateway.records, viewModel.uiState.value.records)
        assertEquals(listOf(30, 60, 90), gateway.requestedLimits)
    }

    @Test
    fun `partial deletion explains that audio may remain in downloads`() = runTest {
        val gateway = FakeRecordingFeatureGateway().apply {
            deletion = RecordingDeletion.AUDIO_UNCONFIRMED
        }
        val viewModel = RecordViewModel(gateway, FakePlaybackController())
        val message = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.messages.first()
        }
        viewModel.delete(record())
        assertEquals("已移除本地记录，音频文件可能仍在下载目录中", message.await())
    }

    @Test
    fun `day playback looks up just the tapped recording without subscribing to the timeline`() = runTest {
        val gateway = FakeRecordingFeatureGateway().apply {
            records = List(90) { record().copy(id = "r$it") }
        }
        val events = mutableListOf<String>()
        val viewModel = RecordViewModel(gateway, FakePlaybackController(events))
        viewModel.toggleDayPlayback("r89")
        viewModel.requestTranscription("r89", TranscriptStatus.NO_SPEECH)
        viewModel.requestTranscription("r31", TranscriptStatus.QUEUED)
        assertEquals(listOf("play:r89"), events)
        assertEquals(listOf("r89"), gateway.transcriptionRequests)
        assertTrue(gateway.requestedLimits.isEmpty())
    }

    @Test
    fun `another recording can queue while repeated taps on one recording share a model check`() = runTest {
        val release = CompletableDeferred<Unit>()
        val gateway = FakeRecordingFeatureGateway()
        var checks = 0
        val service = object : RecordingFeatureGateway by gateway {
            override suspend fun isTranscriptionAvailable(): Boolean {
                if (++checks == 1) release.await()
                return true
            }
        }
        val viewModel = RecordViewModel(service, FakePlaybackController())

        viewModel.requestTranscription(record())
        viewModel.requestTranscription("record_1", TranscriptStatus.NOT_REQUESTED)
        viewModel.requestTranscription("record_2", TranscriptStatus.FAILED)
        assertEquals(listOf("record_2"), gateway.transcriptionRequests)
        release.complete(Unit)
        viewModel.cancelTranscription("record_1")

        assertEquals(2, checks)
        assertEquals(listOf("record_2", "record_1"), gateway.transcriptionRequests)
    }

    @Test
    fun `cancelling a pending check suppresses its late result and allows an immediate retry`() = runTest {
        val release = CompletableDeferred<Unit>()
        val gateway = FakeRecordingFeatureGateway()
        var checks = 0
        val service = object : RecordingFeatureGateway by gateway {
            override suspend fun isTranscriptionAvailable(): Boolean {
                if (++checks == 1) withContext(NonCancellable) { release.await() }
                return true
            }
        }
        val viewModel = RecordViewModel(service, FakePlaybackController())

        viewModel.requestTranscription(record())
        viewModel.cancelTranscription("record_1")
        viewModel.requestTranscription(record())
        assertEquals(listOf("record_1"), gateway.transcriptionRequests)
        release.complete(Unit)

        assertEquals(listOf("record_1"), gateway.transcriptionRequests)
    }

    @Test
    fun `cancel lets the gateway finish an in-flight enqueue before removing it`() = runTest {
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val queue = Mutex()
        val service = object : RecordingFeatureGateway by FakeRecordingFeatureGateway() {
            override suspend fun requestTranscription(recordId: String) = queue.withLock {
                events += "enqueue"
                release.await()
                events += "queued"
                true
            }

            override suspend fun cancelTranscription(recordId: String) = queue.withLock {
                events += "cancel"
                true
            }
        }
        val viewModel = RecordViewModel(service, FakePlaybackController())

        viewModel.requestTranscription(record())
        viewModel.cancelTranscription("record_1")
        release.complete(Unit)

        assertEquals(listOf("enqueue", "queued", "cancel"), events)
    }

    @Test
    fun `cancelled day playback cannot start after the lookup returns`() = runTest {
        val release = CompletableDeferred<Unit>()
        val service = object : RecordingFeatureGateway by FakeRecordingFeatureGateway() {
            override suspend fun findRecording(recordId: String): VoiceRecord {
                withContext(NonCancellable) { release.await() }
                return record()
            }
        }
        val events = mutableListOf<String>()
        val viewModel = RecordViewModel(service, FakePlaybackController(events))

        val lookup = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.toggleDayPlayback("record_1") }
        lookup.cancel()
        release.complete(Unit)
        lookup.join()

        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `unavailable transcription does not block recording controls`() = runTest {
        val gateway = FakeRecordingFeatureGateway(transcriptionAvailable = false)
        val viewModel = RecordViewModel(gateway, FakePlaybackController())
        val message = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.messages.first()
        }

        viewModel.startRecording()
        viewModel.requestTranscription(record())

        assertEquals(1, gateway.startCount)
        assertTrue(gateway.transcriptionRequests.isEmpty())
        assertEquals("SenseVoice 本地模型尚未安装或不可用", message.await())
    }

    @Test
    fun `delete stops playback before delegating to feature gateway`() = runTest {
        val events = mutableListOf<String>()
        val gateway = FakeRecordingFeatureGateway(events = events)
        val playback = FakePlaybackController(events)
        val viewModel = RecordViewModel(gateway, playback)

        viewModel.delete(record())

        assertEquals(listOf("playback-stop:record_1", "delete:record_1"), events)
    }

    @Test
    fun `available transcription delegates by record id`() = runTest {
        val gateway = FakeRecordingFeatureGateway(transcriptionAvailable = true)
        val viewModel = RecordViewModel(gateway, FakePlaybackController())

        viewModel.requestTranscription(record())

        assertEquals(listOf("record_1"), gateway.transcriptionRequests)
    }

    @Test
    fun `retry uses the pending id and a failed retry stays available`() = runTest {
        val gateway = FakeRecordingFeatureGateway()
        val pending = PendingSave("record_2", "content://media/2", 100L, 250L)
        gateway.pendingSaves.value = listOf(pending)
        val viewModel = RecordViewModel(gateway, FakePlaybackController())
        val message = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.messages.first()
        }

        viewModel.retryRecordingSave(viewModel.uiState.first { it.pendingSaves.isNotEmpty() }
            .pendingSaves.single().recordId)

        assertEquals(listOf("record_2"), gateway.retryRequests)
        assertEquals(listOf(pending), viewModel.uiState.value.pendingSaves)
        assertTrue(message.await().contains("保存失败"))
    }

    @Test
    fun `cancelled picker does nothing and a successful copy reports the original is still pending`() = runTest {
        val events = mutableListOf<String>()
        val gateway = FakeRecordingFeatureGateway(events = events)
        val viewModel = RecordViewModel(gateway, FakePlaybackController())
        val message = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.messages.first()
        }
        viewModel.saveRecordingCopy("record_1", null)
        viewModel.saveRecordingCopy("record_2", "content://documents/2")
        assertEquals(listOf("copy:record_2:content://documents/2"), events)
        assertEquals("已另存 M4A 副本，原录音仍待保存", message.await())
        assertTrue(gateway.retryRequests.isEmpty())
    }

    @Test
    fun `write permission failure reports copy failure`() = runTest {
        val gateway = object : RecordingFeatureGateway by FakeRecordingFeatureGateway() {
            override suspend fun saveRecordingCopy(recordId: String, destination: String): Boolean =
                throw SecurityException("write permission revoked")
        }
        val viewModel = RecordViewModel(gateway, FakePlaybackController())
        val message = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.messages.first()
        }
        viewModel.saveRecordingCopy("record_1", "content://documents/1")
        assertTrue(message.await().contains("另存失败"))
    }

    @Test
    fun `recording input level is exposed to the record screen state`() = runTest {
        val gateway = FakeRecordingFeatureGateway()
        val viewModel = RecordViewModel(gateway, FakePlaybackController())
        val updatedState = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.uiState.first { it.recordingInputLevel == 0.7f }
        }

        gateway.inputLevel.value = 0.7f

        assertEquals(0.7f, updatedState.await().recordingInputLevel)
    }

}

private class FakeRecordingFeatureGateway(
    private val transcriptionAvailable: Boolean = true,
    private val events: MutableList<String> = mutableListOf(),
) : RecordingFeatureGateway {
    var records = emptyList<VoiceRecord>()
    val requestedLimits = mutableListOf<Int>()

    override fun recentRecordings(limit: Int): MutableStateFlow<RecordingWindow> {
        requestedLimits += limit
        return MutableStateFlow(RecordingWindow(records.take(limit), records.size))
    }

    override suspend fun findRecording(recordId: String) = records.find { it.id == recordId }
    override suspend fun audioSize(record: VoiceRecord): Long? = null
    override suspend fun transcriptText(recordId: String): String? = null
    override val pendingSaves = MutableStateFlow(emptyList<PendingSave>())
    val retryRequests = mutableListOf<String>()
    override val recordingSession: StateFlow<RecordingSession> =
        MutableStateFlow(RecordingSession.Idle)
    val inputLevel = MutableStateFlow(0f)
    override val recordingInputLevel: StateFlow<Float> = inputLevel
    var deletion = RecordingDeletion.DELETED
    var startCount = 0
    val transcriptionRequests = mutableListOf<String>()

    override fun startRecording() {
        startCount += 1
    }

    override fun stopRecording() = Unit

    override suspend fun retryRecordingSave(recordId: String): Boolean {
        retryRequests += recordId
        return false
    }

    override suspend fun saveRecordingCopy(recordId: String, destination: String): Boolean {
        events += "copy:$recordId:$destination"
        return true
    }

    override suspend fun isTranscriptionAvailable(): Boolean = transcriptionAvailable

    override suspend fun requestTranscription(recordId: String): Boolean {
        transcriptionRequests += recordId
        return true
    }

    override suspend fun cancelTranscription(recordId: String): Boolean = true

    override suspend fun deleteRecording(recordId: String): RecordingDeletion {
        events += "delete:$recordId"
        return deletion
    }
}

private class FakePlaybackController(
    private val events: MutableList<String> = mutableListOf(),
) : PlaybackController {
    override val state: StateFlow<PlaybackState> = MutableStateFlow(PlaybackState())

    override fun toggle(record: VoiceRecord) { events += "play:${record.id}" }

    override fun seekTo(recordId: String, fraction: Float) = Unit

    override fun stop(recordId: String) {
        events += "playback-stop:$recordId"
    }

    override fun release() = Unit
}

private fun record() = VoiceRecord(
    id = "record_1",
    createdAtMillis = 1L,
    durationMillis = 1_000L,
    audioLocation = "content://media/record_1",
    audioCodec = "AAC-LC/M4A",
    status = RecordStatus.RECORDED,
)

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val dispatcher: TestDispatcher = UnconfinedTestDispatcher(),
) : TestWatcher() {
    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}
