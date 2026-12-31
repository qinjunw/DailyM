package com.percontext.app.service.recording

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.percontext.app.data.file.FileAudioFileStore
import com.percontext.app.data.file.PendingAudioRecording
import com.percontext.app.data.file.PendingRecordingSaves
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.PendingSave
import com.percontext.app.domain.recording.RecordingDeletion
import com.percontext.app.domain.repository.VoiceRecordRepository
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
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
    fun `cancelled publish keeps its pending reference and propagates cancellation`() = runTest {
        val calls = mutableListOf<String>()
        val writer = writer(WriterVoiceRecordRepository(calls))
        val target = WriterPendingRecording(calls, CancellationException("cancelled"))
        val result = runCatching { writer.store(target, 1L, 2L) }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(listOf("publish"), calls)
        assertEquals(target.recordId, writer.pendingSaves.first().single().recordId)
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
    fun `an unacknowledged Room commit is confirmed without another insert`() = runTest {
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

        assertEquals(CompletedRecordingWriteResult.Stored, writer.store(target, 10L, 20L))
        assertTrue(writer.pendingSaves.first().isEmpty())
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
        assertFalse(writer.saveCopy(target.recordId, "content://out") { _, _ -> error("unexpected write") })
        assertTrue(repository.added.isEmpty())
        assertEquals(target.recordId, writer.pendingSaves.first().single().recordId)
    }

    @Test
    fun `copy reads only the selected pending audio on IO and preserves retry after write failures`() = runTest {
        val repository = WriterVoiceRecordRepository(mutableListOf(), addFailure = IOException("room failed"))
        val writer = writer(repository)
        val bytes = byteArrayOf(3, 1, 4)
        val first = files.createPendingRecording("record_first")
        val original = File(first.audioLocation).apply { writeBytes(bytes) }
        val second = files.createPendingRecording("record_second")
        File(second.audioLocation).writeBytes(byteArrayOf(8))
        assertEquals(CompletedRecordingWriteResult.Pending, writer.store(first, 1L, 2L))
        assertEquals(CompletedRecordingWriteResult.Pending, writer.store(second, 3L, 4L))
        val before = writer.pendingSaves.first()
        val destination = "content://documents/copy.m4a"
        assertFalse(writer.saveCopy("record_unknown", destination) { _, _ -> error("unexpected write") })
        assertFalse(writer.saveCopy(first.recordId, first.audioLocation) { _, _ -> error("same file") })
        assertFalse(writer.saveCopy(first.recordId, destination) { _, _ -> null })
        val failure = runCatching {
            writer.saveCopy(first.recordId, destination) { _, _ ->
                object : ByteArrayOutputStream() {
                    override fun close() = throw IOException("document write failed")
                }
            }
        }
        assertTrue(failure.exceptionOrNull() is IOException)
        val caller = Thread.currentThread()
        val copy = ByteArrayOutputStream()
        assertTrue(writer.saveCopy(first.recordId, destination) { uri, _ ->
            assertTrue(Thread.currentThread() !== caller)
            assertEquals(destination, uri)
            copy
        })
        assertArrayEquals(bytes, copy.toByteArray())
        assertArrayEquals(bytes, original.readBytes())
        assertEquals(before, writer.pendingSaves.first())
        assertTrue(repository.added.isEmpty())
        repository.addFailure = null
        assertTrue(writer.retry(first.recordId))
        assertEquals(first.recordId, repository.added.single().id)
        assertFalse(writer.saveCopy(first.recordId, destination) { _, _ -> error("already saved") })
        assertEquals(second.recordId, writer.pendingSaves.first().single().recordId)
    }

    @Test
    fun `journal read failure still provides a value for the normal recordings list`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = scope) {
            File(folder.root, "pending.preferences_pb")
        }
        val saves = PendingRecordingSaves(object : DataStore<Preferences> by data {
            override val data = flow<Preferences> { throw IOException("journal unreadable") }
        })
        val writer = CompletedRecordingWriter(WriterVoiceRecordRepository(mutableListOf()), files, saves)
        assertTrue(writer.pendingSaves.first().isEmpty())
    }

    @Test
    fun `deleting a saved recording after failed journal cleanup cannot leave a pending copy`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = scope) {
            File(folder.root, "pending.preferences_pb")
        }
        val saves = PendingRecordingSaves(object : DataStore<Preferences> by data {
            var updates = 0
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                if (++updates in 2..3) throw IOException("cleanup failed")
                return data.updateData(transform)
            }
        })
        val repository = WriterVoiceRecordRepository(mutableListOf())
        val writer = CompletedRecordingWriter(repository, files, saves)
        val target = files.createPendingRecording("record_removed")
        File(target.audioLocation).writeBytes(byteArrayOf(5))
        assertEquals(CompletedRecordingWriteResult.Stored, writer.store(target, 1L, 2L))
        assertEquals(target.recordId, saves.entries.first().single().recordId)
        assertTrue(writer.pendingSaves.first().isEmpty())
        val reopened = CompletedRecordingWriter(repository, files, saves)
        assertTrue(reopened.pendingSaves.first().isEmpty())
        assertFalse(reopened.saveCopy(target.recordId, "content://out") { _, _ -> error("already saved") })
        val blocked = runCatching { reopened.delete(target.recordId, repository::delete) }
        assertTrue(blocked.exceptionOrNull() is IOException)
        assertEquals(target.recordId, repository.added.single().id)
        assertEquals(RecordingDeletion.DELETED, reopened.delete(target.recordId, repository::delete))
        File(target.audioLocation).writeBytes(byteArrayOf(5))
        assertFalse(reopened.retry(target.recordId))
        assertTrue(repository.added.isEmpty())
        assertTrue(writer.pendingSaves.first().isEmpty())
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

    override suspend fun delete(id: String): RecordingDeletion {
        val record = findById(id) ?: return RecordingDeletion.NOT_FOUND
        added.remove(record)
        return if (File(record.audioLocation).delete()) RecordingDeletion.DELETED
        else RecordingDeletion.AUDIO_UNCONFIRMED
    }
}
