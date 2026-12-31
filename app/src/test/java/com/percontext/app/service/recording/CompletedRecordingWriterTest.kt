package com.percontext.app.service.recording

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.percontext.app.data.file.FileAudioFileStore
import com.percontext.app.data.file.PendingAudioRecording
import com.percontext.app.data.file.PendingRecordingSaves
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.PendingSave
import com.percontext.app.domain.recording.RecordingDeletion
import com.percontext.app.domain.repository.VoiceRecordRepository
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompletedRecordingWriterTest {
    @get:Rule
    val folder = TemporaryFolder()
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val files by lazy { FileAudioFileStore(folder.root) }

    @After
    fun closeDataStore() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    private fun writer(
        repository: VoiceRecordRepository,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) = CompletedRecordingWriter(
        repository,
        files,
        PendingRecordingSaves(PreferenceDataStoreFactory.create(scope = scope) {
            File(folder.root, "pending.preferences_pb")
        }),
        dispatcher,
    )

    @Test
    fun `completed PCM recording publishes audio before adding Room record`() = runTest {
        val calls = mutableListOf<String>()
        val target = WriterPendingRecording(calls)
        val repository = WriterVoiceRecordRepository(calls)
        val writer = writer(repository)

        val result = writer.store(
            target = target,
            startedAtMillis = 1_000L,
            stoppedAtMillis = 2_500L,
        )

        assertEquals(CompletedRecordingWriteResult.Stored, result)
        assertTrue(writer.pendingSaves.first().isEmpty())
        assertEquals(listOf("publish", "room"), calls)
        assertEquals(
            VoiceRecord(
                id = target.recordId,
                createdAtMillis = 1_000L,
                durationMillis = 1_500L,
                audioLocation = target.audioLocation,
                audioCodec = "AAC-LC/M4A",
                status = RecordStatus.RECORDED,
            ),
            repository.added.single(),
        )
    }

    @Test
    fun `publish failure keeps completed audio and does not add Room record`() = runTest {
        val calls = mutableListOf<String>()
        val target = WriterPendingRecording(
            calls = calls,
            publishFailure = IllegalStateException("publish failed"),
        )
        val repository = WriterVoiceRecordRepository(calls)

        val writer = writer(repository)
        val result = writer.store(
            target = target,
            startedAtMillis = 1_000L,
            stoppedAtMillis = 2_500L,
        )

        assertEquals(CompletedRecordingWriteResult.Pending, result)
        assertEquals(listOf("publish"), calls)
        assertEquals(emptyList<VoiceRecord>(), repository.added)
        assertEquals(
            listOf(PendingSave(target.recordId, target.audioLocation, 1_000L, 1_500L)),
            writer.pendingSaves.first(),
        )
    }

    @Test
    fun `Room failure retains audio that was already published`() = runTest {
        val calls = mutableListOf<String>()
        val target = WriterPendingRecording(calls)
        val repository = WriterVoiceRecordRepository(
            calls = calls,
            addFailure = IllegalStateException("room failed"),
        )

        val writer = writer(repository)
        val result = writer.store(
            target = target,
            startedAtMillis = 1_000L,
            stoppedAtMillis = 2_500L,
        )

        assertEquals(CompletedRecordingWriteResult.Pending, result)
        assertEquals(listOf("publish", "room"), calls)
        assertEquals(target.recordId, writer.pendingSaves.first().single().recordId)
    }

    @Test
    fun `after restart concurrent retries preserve the original file and add one row per id`() = runTest {
        val repository = WriterVoiceRecordRepository(mutableListOf())
        val first = writer(repository)
        val bytes = byteArrayOf(9, 8, 7)
        val target = files.createPendingRecording("record_first")
        val file = File(target.audioLocation).apply { writeBytes(bytes) }
        val failedPublish = object : PendingAudioRecording by target {
            override fun publish() {
                target.publish()
                error("publish failed")
            }
        }
        assertEquals(CompletedRecordingWriteResult.Pending, first.store(failedPublish, 10L, 60L))
        val second = files.createPendingRecording("record_second")
        File(second.audioLocation).writeBytes(bytes)
        repository.addFailure = IllegalStateException("room failed")
        assertEquals(CompletedRecordingWriteResult.Pending, first.store(second, 150L, 250L))
        scope.coroutineContext.job.cancelAndJoin()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val reopened = writer(repository)
        assertEquals(listOf("record_second", "record_first"), reopened.pendingSaves.first().map { it.recordId })
        repository.addFailure = null
        val one = async { reopened.retry("record_first") }
        val two = async { reopened.retry("record_first") }
        assertTrue(one.await())
        assertTrue(two.await())
        assertEquals("record_second", reopened.pendingSaves.first().single().recordId)
        assertTrue(reopened.retry("record_second"))
        assertTrue(reopened.pendingSaves.first().isEmpty())
        assertEquals(listOf("record_first", "record_second"), repository.added.map { it.id })
        assertEquals(10L, repository.added.first().createdAtMillis)
        assertEquals(50L, repository.added.first().durationMillis)
        assertEquals(file.absolutePath, repository.added.first().audioLocation)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test
    fun `retry of an unacknowledged Room commit clears the reference without another insert`() = runTest {
        val records = WriterVoiceRecordRepository(mutableListOf())
        val repository = object : VoiceRecordRepository by records {
            override suspend fun add(record: VoiceRecord) {
                records.add(record)
                error("commit acknowledgement lost")
            }
        }
        val target = files.createPendingRecording("record_written")
        File(target.audioLocation).writeBytes(byteArrayOf(4))
        val writer = writer(repository)

        assertEquals(CompletedRecordingWriteResult.Pending, writer.store(target, 10L, 20L))
        assertTrue(writer.retry(target.recordId))
        assertEquals(target.recordId, records.added.single().id)
        assertTrue(writer.pendingSaves.first().isEmpty())
    }

    @Test
    fun `failed reference write and publish leave the result unconfirmed without discarding audio`() = runTest {
        val calls = mutableListOf<String>()
        val blocked = folder.newFile("blocked")
        val saves = PendingRecordingSaves(PreferenceDataStoreFactory.create(scope = scope) {
            File(blocked, "pending.preferences_pb")
        })
        val writer = CompletedRecordingWriter(WriterVoiceRecordRepository(calls), files, saves)
        val target = WriterPendingRecording(calls, IllegalStateException("publish failed"))

        assertEquals(CompletedRecordingWriteResult.Unconfirmed, writer.store(target, 1L, 2L))
        assertEquals(listOf("publish"), calls)
    }

    @Test
    fun `missing or unmanaged file stays pending and retry cannot create a record`() = runTest {
        val repository = WriterVoiceRecordRepository(mutableListOf())
        val writer = writer(repository)
        val target = WriterPendingRecording(mutableListOf(), IllegalStateException("publish failed"))
        assertEquals(CompletedRecordingWriteResult.Pending, writer.store(target, 2L, 5L))
        assertFalse(writer.retry(target.recordId))
        assertTrue(repository.added.isEmpty())
        assertEquals(target.recordId, writer.pendingSaves.first().single().recordId)
    }

    @Test
    fun `MediaRecorder entry from Main runs publish and Room writer on IO`() = runBlocking {
        val mainDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "recording-service-main")
        }.asCoroutineDispatcher()
        val ioDispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "recording-writer-io")
        }.asCoroutineDispatcher()
        val calls = ConcurrentLinkedQueue<String>()
        val target = WriterPendingRecording(
            calls = calls,
            onPublish = { calls += "publish@${threadName()}" },
        )
        val repository = WriterVoiceRecordRepository(
            calls = calls,
            onAdd = { calls += "room@${threadName()}" },
        )
        try {
            withContext(mainDispatcher) {
                calls += "entry@${threadName()}"
                val result = writer(repository, ioDispatcher).store(
                    target = target,
                    startedAtMillis = 1_000L,
                    stoppedAtMillis = 2_500L,
                )
                calls += "result@${threadName()}"
                assertEquals(CompletedRecordingWriteResult.Stored, result)
            }

            assertEquals(
                listOf(
                    "entry@recording-service-main",
                    "publish",
                    "publish@recording-writer-io",
                    "room",
                    "room@recording-writer-io",
                    "result@recording-service-main",
                ),
                calls.toList(),
            )
        } finally {
            mainDispatcher.close()
            ioDispatcher.close()
        }
    }
}

private fun threadName(): String = Thread.currentThread().name.substringBefore(" @")

private class WriterPendingRecording(
    private val calls: MutableCollection<String>,
    private val publishFailure: Throwable? = null,
    private val onPublish: () -> Unit = {},
) : PendingAudioRecording {
    override val recordId = "record_writer"
    override val audioLocation = "content://record_writer"
    override val fileDescriptor = FileDescriptor()

    override fun publish() {
        calls += "publish"
        onPublish()
        publishFailure?.let { throw it }
    }

    override fun discard() {
        calls += "discard"
    }
}

private class WriterVoiceRecordRepository(
    private val calls: MutableCollection<String>,
    var addFailure: Throwable? = null,
    private val onAdd: () -> Unit = {},
) : VoiceRecordRepository {
    val added = mutableListOf<VoiceRecord>()

    override suspend fun add(record: VoiceRecord) {
        calls += "room"
        onAdd()
        addFailure?.let { throw it }
        added += record
    }

    override suspend fun findById(id: String): VoiceRecord? = added.firstOrNull { it.id == id }

    override suspend fun delete(id: String) = RecordingDeletion.NOT_FOUND
}
