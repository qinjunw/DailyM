package com.percontext.app.data.db

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DailyContextDaoTest {
    @Test
    fun bothRevisionsSurviveSourceDeletionAndRollBackTogetherOnSaveFailure() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder<PerContextDatabase>(context)
            .setDriver(AndroidSQLiteDriver())
            .build()
        try {
            database.recordDao().insert(
                RecordEntity("r", 1L, 1000L, "/r.m4a", "AAC", "RECORDED", "PROCESSING", "NOT_REQUESTED"),
            )
            database.transcriptDao().saveOrRepairSuccessfulTranscript(
                null,
                TranscriptEntity("t", "r", "原文", "zh", "sherpa-onnx", "sensevoice", 2L, 2L),
                emptyList(),
            )
            val dao = database.dailyContextDao()
            val first = review("第一版", 10L)
            val second = review("第二版", 20L)
            val third = review("第三版", 30L)
            val source = DailyContextSourceEntity(first.dayKey, "r", "t", 0, 1L)
            assertTrue(dao.queueIfAvailable(first.pending("first")))
            dao.saveWithSources("first", first, listOf(source))
            assertNull(dao.findPrevious(first.dayKey))
            assertEquals(listOf(first.dayKey), dao.observeDays(first.dayKey, "2099-01-01").first())
            assertEquals(emptyList<String>(), dao.observeDays("1970-01-01", first.dayKey).first())
            assertEquals(first, dao.observeDay(first.dayKey).first()?.context)
            assertNull(dao.observeDay("1970-01-01").first())
            assertTrue(dao.queueIfAvailable(second.pending("second")))
            assertEquals(1, dao.markProcessing(first.dayKey, "second", 19L))
            dao.saveWithSources("second", second, listOf(source))
            assertEquals(first.structuredJson, dao.findPrevious(first.dayKey)?.structuredJson)
            assertEquals(first.generatedAtMillis, dao.findPrevious(first.dayKey)?.generatedAtMillis)

            assertTrue(dao.queueIfAvailable(third.pending("third")))
            assertEquals(1, dao.markProcessing(first.dayKey, "third", 29L))
            val processing = second.copy(status = "PROCESSING", requestId = "third", updatedAtMillis = 29L)
            val failed = runCatching { dao.saveWithSources("third", third, listOf(source, source)) }
            assertTrue(failed.isFailure)
            assertEquals(processing, dao.findEntity(first.dayKey))
            assertEquals(first.structuredJson, dao.findPrevious(first.dayKey)?.structuredJson)
            assertEquals(1, dao.find(first.dayKey)?.sourceCount)

            dao.saveWithSources("third", third, listOf(source))
            database.recordDao().deleteById("r")
            assertEquals(0, dao.find(first.dayKey)?.sourceCount)
            assertEquals(third, dao.findEntity(first.dayKey))
            assertEquals(second.structuredJson, dao.findPrevious(first.dayKey)?.structuredJson)
        } finally {
            database.close()
        }
    }

    @Test
    fun onlyTheShownWaitingRequestCanBeCancelledAndItsWorkerCannotStart() = runTest {
        val database = Room.inMemoryDatabaseBuilder<PerContextDatabase>(
            ApplicationProvider.getApplicationContext<Context>(),
        ).setDriver(AndroidSQLiteDriver()).build()
        try {
            val dao = database.dailyContextDao()
            val original = review("已有回顾", 10L)
            val day = original.dayKey
            dao.insertIfAbsent(original)
            assertTrue(dao.queueIfAvailable(original.pending("waiting")))
            assertEquals(0, dao.cancelQueued(day, "old", 11L))
            assertEquals(1, dao.cancelQueued(day, "waiting", 12L))
            assertEquals(0, dao.markProcessing(day, "waiting", 13L))
            assertEquals(original.structuredJson, dao.findEntity(day)?.structuredJson)
            assertEquals("CANCELLED", dao.findEntity(day)?.failureCode)
            assertNull(dao.findPrevious(day))
            assertTrue(dao.queueIfAvailable(original.pending("retry")))
            assertEquals(0, dao.cancelQueued(day, "waiting", 14L))
            assertEquals(1, dao.markProcessing(day, "retry", 15L))
            assertEquals(0, dao.cancelQueued(day, "retry", 16L))
            assertEquals("PROCESSING", dao.findEntity(day)?.status)
        } finally {
            database.close()
        }
    }

    @Test
    fun onlyTheActiveRequestCanChangeTheReviewOrReplaceThePreviousVersion() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder<PerContextDatabase>(context)
            .setDriver(AndroidSQLiteDriver())
            .build()
        try {
            val dao = database.dailyContextDao()
            val first = review("第一版", 10L)
            val second = review("第二版", 20L)
            val day = first.dayKey
            assertTrue(dao.queueIfAvailable(first.pending("first")))
            assertFalse(dao.queueIfAvailable(second.pending("second")))
            dao.saveWithSources("first", first, emptyList())
            assertTrue(dao.queueIfAvailable(second.pending("second")))
            assertEquals(0, dao.markProcessing(day, "first", 15L))
            dao.markFailed(day, "first", "CANCELLED", 16L)
            dao.saveWithSources("first", first, emptyList())
            assertEquals("second", dao.findEntity(day)?.requestId)
            assertEquals(1, dao.markProcessing(day, "second", 19L))
            dao.saveWithSources("second", second, emptyList())

            assertEquals(0, dao.markProcessing(day, "second", 21L))
            dao.saveWithSources("second", second, emptyList())
            dao.markFailed(day, "second", "CANCELLED", 22L)
            assertEquals(second, dao.findEntity(day))
            assertEquals(first.structuredJson, dao.findPrevious(day)?.structuredJson)
        } finally {
            database.close()
        }
    }

    private fun DailyContextEntity.pending(id: String) = copy(
        status = "QUEUED",
        structuredJson = null,
        requestId = id,
        updatedAtMillis = updatedAtMillis - 2,
    )

    private fun review(title: String, time: Long) = DailyContextEntity(
        dayKey = "2026-08-27",
        zoneId = "UTC",
        title = title,
        summary = "摘要",
        structuredJson = """{"title":"$title","summary":"摘要","topics":[],"ideas":[],"questions":[],"decisions":[],"todos":[]}""",
        schemaVersion = "daily_context.v1",
        providerId = "custom",
        model = "local",
        status = "SUCCEEDED",
        inputFingerprint = "input",
        generatedAtMillis = time,
        updatedAtMillis = time,
        failureCode = null,
    )
}
