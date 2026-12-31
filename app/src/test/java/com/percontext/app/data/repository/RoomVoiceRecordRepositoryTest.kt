package com.percontext.app.data.repository

import com.percontext.app.data.db.RecordDao
import com.percontext.app.data.db.RecordEntity
import com.percontext.app.data.db.RecordListRow
import com.percontext.app.data.db.RecordSummaryRow
import com.percontext.app.data.file.AudioFileStore
import com.percontext.app.data.file.FileAudioFileStore
import com.percontext.app.domain.dailycontext.LocalDateRange
import com.percontext.app.domain.model.RecordStatus
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.recording.RecordingDeletion
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoomVoiceRecordRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `maps persisted records without losing fact status`() = runTest {
        val dao = FakeRecordDao(
            RecordEntity(
                id = "record_1",
                createdAtMillis = 10L,
                durationMillis = 20L,
                audioLocation = "/recordings/record_1.m4a",
                audioCodec = "AAC",
                recordStatus = "RECORDED",
                transcriptStatus = "NOT_REQUESTED",
                contextStatus = "NOT_REQUESTED",
            ),
        )
        val repository = RoomVoiceRecordRepository(
            recordDao = dao,
            audioFileStore = FileAudioFileStore(temporaryFolder.newFolder("recordings")),
        )

        val record = repository.observeRecent(30).first().records.single()

        assertEquals("record_1", record.id)
        assertEquals(RecordStatus.RECORDED, record.status)
        assertEquals(20L, record.durationMillis)
    }

    @Test
    fun `delete removes database row and owned audio`() = runTest {
        val recordingsDirectory = temporaryFolder.newFolder("recordings")
        val fileStore = FileAudioFileStore(recordingsDirectory)
        val pending = fileStore.createPendingRecording("record_1")
        val audio = File(pending.audioLocation).apply { writeBytes(byteArrayOf(1)) }
        pending.publish()
        val dao = FakeRecordDao(entity(audio.absolutePath))
        val repository = RoomVoiceRecordRepository(dao, fileStore)

        val deleted = repository.delete("record_1")

        assertEquals(RecordingDeletion.DELETED, deleted)
        assertFalse(audio.exists())
        assertNull(dao.findById("record_1"))
    }

    @Test
    fun `delete removes database row without touching an outside file`() = runTest {
        val recordingsDirectory = temporaryFolder.newFolder("recordings")
        val outside = temporaryFolder.newFile("outside.m4a").apply { writeBytes(byteArrayOf(1)) }
        val dao = FakeRecordDao(entity(outside.absolutePath))
        val repository = RoomVoiceRecordRepository(dao, FileAudioFileStore(recordingsDirectory))

        val deleted = repository.delete("record_1")

        assertEquals(RecordingDeletion.AUDIO_UNCONFIRMED, deleted)
        assertTrue(outside.exists())
        assertNull(dao.findById("record_1"))
    }

    @Test
    fun `media store exception after deleting the row is reported as partial deletion`() = runTest {
        val dao = FakeRecordDao(entity("audio"))
        val files = object : AudioFileStore by FileAudioFileStore(temporaryFolder.newFolder()) {
            override fun deleteOwnedFile(audioLocation: String): Boolean = error("unavailable")
        }
        val repository = RoomVoiceRecordRepository(dao, files)

        assertEquals(RecordingDeletion.AUDIO_UNCONFIRMED, repository.delete("record_1"))
        assertNull(dao.findById("record_1"))
        assertEquals(RecordingDeletion.NOT_FOUND, repository.delete("record_1"))
    }

    @Test
    fun `database failure leaves audio untouched`() = runTest {
        val recordingsDirectory = temporaryFolder.newFolder("recordings")
        val fileStore = FileAudioFileStore(recordingsDirectory)
        val pending = fileStore.createPendingRecording("record_1")
        val audio = File(pending.audioLocation).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        pending.publish()
        val dao = FakeRecordDao(entity(audio.absolutePath)).apply {
            deleteFailure = IllegalStateException("database unavailable")
        }
        val repository = RoomVoiceRecordRepository(dao, fileStore)

        val failure = runCatching { repository.delete("record_1") }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(audio.isFile)
        assertEquals(byteArrayOf(1, 2, 3).toList(), audio.readBytes().toList())
        assertEquals("record_1", dao.findById("record_1")?.id)
    }

    @Test
    fun `reads the size of an owned recording on demand`() = runTest {
        val recordingsDirectory = temporaryFolder.newFolder("recordings")
        val fileStore = FileAudioFileStore(recordingsDirectory)
        val pending = fileStore.createPendingRecording("record_1")
        val audio = File(pending.audioLocation).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        pending.publish()
        val repository = RoomVoiceRecordRepository(
            recordDao = FakeRecordDao(entity(audio.absolutePath)),
            audioFileStore = fileStore,
        )

        assertEquals(4L, repository.audioSize(requireNotNull(repository.findById("record_1"))))
    }

    @Test
    fun `browsing a year of history does not inspect audio files`() = runTest {
        val dayMillis = 86_400_000L
        val rows = List(3_650) { index ->
            entity("file_$index").copy(id = "record_$index", createdAtMillis = index / 10 * dayMillis)
        }
        val dao = FakeRecordDao(*rows.toTypedArray())
        var sizeQueries = 0
        val store = object : AudioFileStore by FileAudioFileStore(temporaryFolder.newFolder()) {
            override fun sizeOfOwnedFile(audioLocation: String): Long {
                sizeQueries++
                return 1024L
            }
        }
        val repository = RoomVoiceRecordRepository(dao, store)

        val recent = repository.observeRecent(30).first()
        val range = LocalDateRange(LocalDate.of(1970, 1, 1), LocalDate.of(1970, 2, 1), "UTC")
        val january = repository.recordingsByDay(range).first()
        assertEquals(3_650, recent.totalCount)
        assertEquals(30, recent.records.size)
        assertEquals(31, january.size)
        assertEquals(310, january.values.sumOf { it.size })
        assertEquals(0, sizeQueries)
        assertEquals(0, dao.transcriptQueries)

        assertEquals(1024L, repository.audioSize(recent.records.first()))
        assertEquals(1, sizeQueries)
        assertEquals("转写", repository.transcriptText(recent.records.first().id))
        assertEquals(1, dao.transcriptQueries)
    }

    private fun entity(audioLocation: String) = RecordEntity(
        id = "record_1",
        createdAtMillis = 10L,
        durationMillis = 20L,
        audioLocation = audioLocation,
        audioCodec = "AAC",
        recordStatus = "RECORDED",
        transcriptStatus = "NOT_REQUESTED",
        contextStatus = "NOT_REQUESTED",
    )
}

private class FakeRecordDao(
    vararg initial: RecordEntity,
) : RecordDao {
    private val state = MutableStateFlow(initial.toList())
    var deleteFailure: Throwable? = null

    var transcriptQueries = 0

    override fun observeRecent(limit: Int): Flow<List<RecordListRow>> = state.map { rows ->
        rows.sortedByDescending { it.createdAtMillis }.take(limit).map { RecordListRow(it, rows.size) }
    }

    override fun observeSummaries(startMillis: Long, endExclusiveMillis: Long) = state.map { rows ->
        rows.filter { it.createdAtMillis in startMillis until endExclusiveMillis }
            .map { RecordSummaryRow(it.id, it.createdAtMillis, it.durationMillis, it.transcriptStatus) }
    }

    override suspend fun insert(record: RecordEntity) {
        state.value = state.value.filterNot { it.id == record.id } + record
    }

    override suspend fun findById(id: String): RecordEntity? = state.value.firstOrNull { it.id == id }

    override suspend fun transcriptText(id: String): String? {
        transcriptQueries++
        return findById(id)?.let { "转写" }
    }

    override suspend fun deleteById(id: String): Int {
        deleteFailure?.let { throw it }
        val previousSize = state.value.size
        state.value = state.value.filterNot { it.id == id }
        return previousSize - state.value.size
    }
}
