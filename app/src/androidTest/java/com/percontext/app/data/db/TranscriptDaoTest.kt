package com.percontext.app.data.db

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TranscriptDaoTest {
    private lateinit var database: PerContextDatabase
    private lateinit var recordDao: RecordDao
    private lateinit var transcriptDao: TranscriptDao

    @Before
    fun createDatabase() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder<PerContextDatabase>(context)
            .setDriver(AndroidSQLiteDriver())
            .build()
        recordDao = database.recordDao()
        transcriptDao = database.transcriptDao()
    }

    @After
    fun closeDatabase() {
        database.close()
    }

    @Test
    fun queueRequestUsesAtomicStatusTransition() = runTest {
        recordDao.insert(record())

        assertEquals(1, transcriptDao.queueIfRequestable("record_1", "first"))
        assertEquals(0, transcriptDao.queueIfRequestable("record_1", "second"))
        assertEquals("QUEUED", recordDao.findById("record_1")?.transcriptStatus)
        assertEquals("first", recordDao.findById("record_1")?.transcriptionRequestId)
    }

    @Test
    fun cancelledWorkerCannotFinishOrCancelItsReplacement() = runTest {
        recordDao.insert(record().copy(transcriptStatus = "QUEUED"))
        assertEquals(1, transcriptDao.updateStatus("record_1", null, "PROCESSING"))
        assertEquals(1, transcriptDao.cancelIfActive("record_1"))
        assertEquals(1, transcriptDao.queueIfRequestable("record_1", "first"))
        assertEquals(0, transcriptDao.updateStatus("record_1", null, "NOT_REQUESTED"))
        assertEquals(1, transcriptDao.updateStatus("record_1", "first", "PROCESSING"))
        assertEquals(1, transcriptDao.cancelIfActive("record_1"))
        assertEquals(1, transcriptDao.queueIfRequestable("record_1", "retry"))
        assertEquals(0, transcriptDao.updateStatus("record_1", "first", "NOT_REQUESTED"))
        assertEquals(0, transcriptDao.updateStatus("record_1", "first", "FAILED"))
        transcriptDao.saveSuccessfulTranscriptIfAbsent("first", transcript("旧结果"), emptyList())
        assertEquals(null, transcriptDao.findByRecordId("record_1"))
        assertEquals("retry", recordDao.findById("record_1")?.transcriptionRequestId)
        assertEquals("QUEUED", recordDao.findById("record_1")?.transcriptStatus)

        assertEquals(1, transcriptDao.updateStatus("record_1", "retry", "PROCESSING"))
        assertEquals(1, transcriptDao.updateStatus("record_1", "retry", "QUEUED"))
        assertEquals("retry", recordDao.findById("record_1")?.transcriptionRequestId)
        assertEquals(1, transcriptDao.updateStatus("record_1", "retry", "PROCESSING"))
        transcriptDao.saveSuccessfulTranscriptIfAbsent("retry", transcript("新结果"), emptyList())
        assertEquals(0, transcriptDao.updateStatus("record_1", "retry", "NOT_REQUESTED"))
        assertEquals(0, transcriptDao.cancelIfActive("record_1"))
        assertEquals("新结果", transcriptDao.findByRecordId("record_1")?.rawText)
        assertEquals("SUCCEEDED", recordDao.findById("record_1")?.transcriptStatus)
    }

    @Test
    fun retryRepairsOnlyInvalidTextAndPreservesDailyContextReference() = runTest {
        recordDao.insert(record().copy(transcriptStatus = "NO_SPEECH"))
        val legacy = transcript("。").copy(id = "legacy_id")
        transcriptDao.insertTranscript(legacy)
        transcriptDao.insertSegments(listOf(segment("old", "。").copy(transcriptId = legacy.id)))
        val contexts = database.dailyContextDao()
        val day = "2026-08-27"
        contexts.insertIfAbsent(
            DailyContextEntity(
                dayKey = day, zoneId = "Asia/Hong_Kong", title = "当天", summary = "旧摘要",
                structuredJson = "{}", schemaVersion = "daily_context.v1", providerId = null,
                model = null, status = "SUCCEEDED", inputFingerprint = "original",
                generatedAtMillis = 5L, updatedAtMillis = 5L, failureCode = null,
            ),
        )
        contexts.insertSources(listOf(DailyContextSourceEntity(day, "record_1", legacy.id, 0, 1L)))

        assertEquals(1, transcriptDao.queueIfRequestable("record_1", "first"))
        assertEquals(1, transcriptDao.updateStatus("record_1", "first", "NO_SPEECH"))
        assertEquals(legacy, transcriptDao.findByRecordId("record_1"))
        assertEquals(1, transcriptDao.queueIfRequestable("record_1", "retry"))
        assertEquals(1, transcriptDao.updateStatus("record_1", "retry", "PROCESSING"))
        transcriptDao.saveSuccessfulTranscriptIfAbsent(
            requestId = "retry",
            transcript = transcript("好").copy(createdAtMillis = 25L, updatedAtMillis = 25L),
            segments = listOf(segment("new", "好")),
        )

        assertEquals(legacy.copy(rawText = "好", updatedAtMillis = 25L), transcriptDao.findByRecordId("record_1"))
        assertEquals(listOf("好"), transcriptDao.findSegments(legacy.id).map { it.text })
        assertEquals(1, contexts.find(day)?.sourceCount)
        assertEquals("旧摘要", contexts.findEntity(day)?.summary)
    }

    @Test
    fun successfulTranscriptIsSavedOnceAndRemainsImmutable() = runTest {
        recordDao.insert(record())
        assertEquals(1, transcriptDao.queueIfRequestable("record_1", "first"))
        assertEquals(1, transcriptDao.updateStatus("record_1", "first", "PROCESSING"))
        val transcript = transcript(text = "第一版")
        transcriptDao.saveSuccessfulTranscriptIfAbsent(
            requestId = "first",
            transcript = transcript,
            segments = listOf(segment(id = "old_0", text = "旧")),
        )

        transcriptDao.saveSuccessfulTranscriptIfAbsent(
            requestId = "first",
            transcript = transcript.copy(
                id = "replacement_transcript",
                rawText = "第二版",
                language = "en",
                provider = "replacement-provider",
                model = "replacement-model",
                updatedAtMillis = 20L,
            ),
            segments = listOf(segment(id = "new_0", text = "新")),
        )

        assertEquals("SUCCEEDED", recordDao.findById("record_1")?.transcriptStatus)
        assertEquals(0, transcriptDao.queueIfRequestable("record_1", "retry"))
        assertEquals("transcript_record_1", transcriptDao.findByRecordId("record_1")?.id)
        assertEquals("第一版", transcriptDao.findByRecordId("record_1")?.rawText)
        assertEquals("zh", transcriptDao.findByRecordId("record_1")?.language)
        assertEquals("sherpa-onnx", transcriptDao.findByRecordId("record_1")?.provider)
        assertEquals(
            "sensevoice-int8-2024-07-17",
            transcriptDao.findByRecordId("record_1")?.model,
        )
        assertEquals(
            listOf("旧"),
            transcriptDao.findSegments("transcript_record_1").map(TranscriptSegmentEntity::text),
        )
    }

    private fun record() = RecordEntity(
        id = "record_1",
        createdAtMillis = 1L,
        durationMillis = 1_000L,
        audioLocation = "/recordings/record_1.m4a",
        audioCodec = "AAC-LC/M4A",
        recordStatus = "RECORDED",
        transcriptStatus = "NOT_REQUESTED",
        contextStatus = "NOT_REQUESTED",
    )

    private fun transcript(text: String) = TranscriptEntity(
        id = "transcript_record_1",
        recordId = "record_1",
        rawText = text,
        language = "zh",
        provider = "sherpa-onnx",
        model = "sensevoice-int8-2024-07-17",
        createdAtMillis = 10L,
        updatedAtMillis = 10L,
    )

    private fun segment(id: String, text: String) = TranscriptSegmentEntity(
        id = id,
        transcriptId = "transcript_record_1",
        position = 0,
        startMillis = 0L,
        endMillis = 100L,
        text = text,
    )
}
