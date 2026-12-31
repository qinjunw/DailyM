package com.percontext.app.data.repository

import com.percontext.app.data.db.DailyContextDao
import com.percontext.app.data.db.DailyContextEntity
import com.percontext.app.data.db.DailyContextRow
import com.percontext.app.data.db.DailyContextSourceEntity
import com.percontext.app.data.db.PreviousDailyContextEntity
import com.percontext.app.domain.dailycontext.DailyContext
import com.percontext.app.domain.dailycontext.DailyContextContent
import com.percontext.app.domain.dailycontext.DailyContextFailureCode
import com.percontext.app.domain.dailycontext.DailyContextRequest
import com.percontext.app.domain.dailycontext.DailyContextScope
import com.percontext.app.domain.dailycontext.DailyContextSource
import com.percontext.app.domain.dailycontext.DailyContextStatus
import com.percontext.app.domain.dailycontext.revision
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomDailyContextRepositoryTest {
    @Test
    fun `successful context persists structured content and ordered sources`() = runTest {
        val dao = FakeDailyContextDao()
        val repository = RoomDailyContextRepository(dao)
        val context = successfulContext()

        repository.storeReview(
            context,
            listOf(
                DailyContextSource("record_1", "transcript_1", 10L, "第一条", 0),
                DailyContextSource("record_2", "transcript_2", 20L, "第二条", 1),
            ),
        )

        val restored = requireNotNull(repository.observeDay("2026-08-27").first())
        assertEquals("每日回顾", restored.content?.title)
        assertEquals(2, restored.sourceCount)
        assertEquals(listOf(0, 1), dao.sources.map { it.position })
    }

    @Test
    fun `successful context restores normalized summary paragraphs`() = runTest {
        val dao = FakeDailyContextDao()
        val repository = RoomDailyContextRepository(dao)
        val original = successfulContext()
        val context = original.copy(
            content = requireNotNull(original.content).copy(summary = "第一段。\n\n第二段。"),
            structuredJson = PARAGRAPH_JSON,
        )

        repository.storeReview(context, emptyList())

        assertEquals("第一段。\n\n第二段。", requireNotNull(repository.observeDay("2026-08-27").first()).content?.summary)
    }

    @Test
    fun `failed refresh changes status without removing last successful content`() = runTest {
        val dao = FakeDailyContextDao()
        val repository = RoomDailyContextRepository(dao)
        repository.storeReview(
            successfulContext(),
            listOf(DailyContextSource("record_1", "transcript_1", 10L, "第一条", 0)),
        )

        repository.markFailed(
            request = repository.queue(),
            failureCode = DailyContextFailureCode.PROVIDER_ERROR,
            updatedAtMillis = 200L,
        )

        val restored = requireNotNull(repository.observeDay("2026-08-27").first())
        assertEquals(DailyContextStatus.FAILED, restored.status)
        assertEquals(DailyContextFailureCode.PROVIDER_ERROR, restored.failureCode)
        assertEquals("每日回顾", restored.content?.title)
        assertEquals(1, restored.sourceCount)
        assertNotNull(restored.structuredJson)
    }

    @Test
    fun `queue cancellation uses the displayed request and leaves the last review readable`() = runTest {
        val repository = RoomDailyContextRepository(FakeDailyContextDao())
        val original = successfulContext()
        val day = original.dayKey
        repository.storeReview(original, emptyList())
        val waiting = repository.queue()
        val shown = requireNotNull(repository.observeDay(day).first())
        assertEquals(waiting.id.toString(), shown.requestId)
        assertTrue(repository.cancelQueued(day, requireNotNull(shown.requestId)))
        val after = requireNotNull(repository.find(day))
        assertEquals(null, after.requestId)
        assertEquals(DailyContextFailureCode.CANCELLED, after.failureCode)
        assertEquals(original.content, after.content)
        assertEquals(null, repository.findPrevious(day))
        assertEquals(false, repository.markProcessing(waiting, 200L))
    }

    @Test
    fun `processing refresh keeps the fingerprint of the displayed successful content`() = runTest {
        val dao = FakeDailyContextDao()
        val repository = RoomDailyContextRepository(dao)
        repository.storeReview(
            successfulContext(),
            listOf(DailyContextSource("record_1", "transcript_1", 10L, "第一条", 0)),
        )

        val request = repository.queue(fingerprint = "replacement-fingerprint")
        assertTrue(repository.markProcessing(request, 200L))

        val restored = requireNotNull(repository.observeDay("2026-08-27").first())
        assertEquals("fingerprint", restored.inputFingerprint)
        assertEquals("每日回顾", restored.content?.title)
    }

    @Test
    fun `refresh in another time zone keeps the displayed reviews zone until success`() = runTest {
        val repository = RoomDailyContextRepository(FakeDailyContextDao())
        val original = successfulContext()
        repository.storeReview(original, emptyList())
        val request = repository.queue(zone = "UTC", at = 110L)
        assertEquals(original.zoneId, repository.find(original.dayKey)?.zoneId)
        assertTrue(repository.markProcessing(request, 120L))
        assertEquals(original.zoneId, repository.find(original.dayKey)?.zoneId)
        repository.markFailed(request, DailyContextFailureCode.CANCELLED, 130L)
        assertEquals(original.zoneId, repository.find(original.dayKey)?.zoneId)
        repository.storeReview(original.copy(zoneId = "UTC"), emptyList())
        assertEquals("UTC", repository.find(original.dayKey)?.zoneId)
    }

    @Test
    fun `only a successful refresh advances the previous revision`() = runTest {
        val dao = FakeDailyContextDao()
        val repository = RoomDailyContextRepository(dao)
        val first = successfulContext()
        val day = first.dayKey
        repository.storeReview(first, emptyList())
        assertEquals(null, repository.findPrevious(day))

        val second = first.copy(
            zoneId = "UTC",
            content = requireNotNull(first.content).copy(title = "第二版"),
            structuredJson = COMPLETE_JSON.replace("每日回顾", "第二版"),
            generatedAtMillis = 200L,
            providerId = "custom",
            model = "second-model",
        )
        repository.storeReview(second, emptyList())
        assertEquals(first.revision(), repository.findPrevious(day))
        assertEquals(null, repository.findPrevious("2026-08-26"))

        listOf(DailyContextFailureCode.PROVIDER_ERROR, DailyContextFailureCode.CANCELLED).forEach { code ->
            val request = repository.queue("Asia/Tokyo", "third", 210L)
            assertTrue(repository.markProcessing(request, 220L))
            repository.markFailed(request, code, 230L)
            assertEquals(second.revision(), repository.find(day)?.revision())
            assertEquals(first.revision(), repository.findPrevious(day))
        }

        val third = first.copy(generatedAtMillis = 300L)
        repository.storeReview(third, emptyList())
        assertEquals(third.revision(), repository.find(day)?.revision())
        assertEquals(second.revision(), repository.findPrevious(day))
    }

    private suspend fun RoomDailyContextRepository.queue(
        zone: String = "Asia/Hong_Kong",
        fingerprint: String = "fingerprint",
        at: Long = 150L,
    ): DailyContextRequest {
        val request = DailyContextRequest(DailyContextScope("2026-08-27", zone, fingerprint, "provider"))
        assertTrue(markQueued(request, at))
        return request
    }

    private suspend fun RoomDailyContextRepository.storeReview(
        context: DailyContext,
        sources: List<DailyContextSource>,
    ) {
        val request = queue(context.zoneId, checkNotNull(context.inputFingerprint), context.updatedAtMillis - 2)
        assertTrue(markProcessing(request, context.updatedAtMillis - 1))
        saveSuccessful(request, context, sources)
    }

    private fun successfulContext() = DailyContext(
        dayKey = "2026-08-27",
        zoneId = "Asia/Hong_Kong",
        content = DailyContextContent(
            title = "每日回顾",
            summary = "完成数据层测试",
            topics = listOf("Android"),
            ideas = emptyList(),
            questions = emptyList(),
            decisions = emptyList(),
            todos = emptyList(),
        ),
        structuredJson = COMPLETE_JSON,
        providerId = "deepseek",
        model = "deepseek-v4-flash",
        status = DailyContextStatus.SUCCEEDED,
        inputFingerprint = "fingerprint",
        sourceCount = 1,
        generatedAtMillis = 100L,
        updatedAtMillis = 100L,
    )

    private companion object {
        const val COMPLETE_JSON =
            """{"title":"每日回顾","summary":"完成数据层测试","topics":["Android"],"ideas":[],"questions":[],"decisions":[],"todos":[]}"""
        const val PARAGRAPH_JSON =
            """{"title":"每日回顾","summary":"第一段。\r\n\r\n第二段。","topics":[],"ideas":[],"questions":[],"decisions":[],"todos":[]}"""
    }
}

private class FakeDailyContextDao : DailyContextDao {
    private val state = MutableStateFlow<List<DailyContextRow>>(emptyList())
    private var entity: DailyContextEntity? = null
    private var previous: PreviousDailyContextEntity? = null
    var sources: List<DailyContextSourceEntity> = emptyList()

    override fun observeDays(firstDay: String, endExclusive: String) = state.map { rows ->
        rows.filter { it.context.structuredJson != null }.map { it.context.dayKey }
            .filter { it >= firstDay && it < endExclusive }
    }

    override fun observeDay(dayKey: String): Flow<DailyContextRow?> =
        state.map { rows -> rows.singleOrNull { it.context.dayKey == dayKey } }

    override suspend fun findEntity(dayKey: String): DailyContextEntity? =
        entity?.takeIf { it.dayKey == dayKey }

    override suspend fun find(dayKey: String): DailyContextRow? =
        state.value.singleOrNull()?.takeIf { it.context.dayKey == dayKey }

    override suspend fun findPrevious(dayKey: String) = previous?.takeIf { it.dayKey == dayKey }

    override suspend fun retainPrevious(dayKey: String) {
        val current = findEntity(dayKey) ?: return
        previous = PreviousDailyContextEntity(
            current.dayKey,
            current.zoneId,
            current.structuredJson ?: return,
            current.schemaVersion,
            current.providerId,
            current.model,
            current.generatedAtMillis,
        )
    }

    override suspend fun insertIfAbsent(context: DailyContextEntity): Long {
        if (entity != null) return -1L
        entity = context
        publish()
        return 1L
    }

    override suspend fun update(context: DailyContextEntity): Int {
        if (entity?.dayKey != context.dayKey) return 0
        entity = context
        publish()
        return 1
    }

    override suspend fun cancelQueued(dayKey: String, requestId: String, updatedAtMillis: Long): Int {
        val current = findEntity(dayKey)
        if (current?.status != "QUEUED" || current.requestId != requestId) return 0
        markFailed(dayKey, requestId, "CANCELLED", updatedAtMillis)
        return 1
    }

    override suspend fun markProcessing(dayKey: String, requestId: String, updatedAtMillis: Long): Int {
        val current = findEntity(dayKey)?.takeIf { it.requestId == requestId } ?: return 0
        return update(current.copy(status = "PROCESSING", updatedAtMillis = updatedAtMillis))
    }

    override suspend fun markFailed(dayKey: String, requestId: String, failureCode: String, updatedAtMillis: Long) {
        val current = findEntity(dayKey)?.takeIf { it.requestId == requestId } ?: return
        update(
            current.copy(
                status = "FAILED",
                requestId = null,
                failureCode = failureCode,
                updatedAtMillis = updatedAtMillis,
            ),
        )
    }

    override suspend fun deleteSources(dayKey: String) {
        sources = sources.filterNot { it.dayKey == dayKey }
        publish()
    }

    override suspend fun insertSources(sources: List<DailyContextSourceEntity>) {
        this.sources = this.sources + sources
        publish()
    }

    private fun publish() {
        state.value = entity?.let { listOf(DailyContextRow(it, sources.size)) }.orEmpty()
    }
}
