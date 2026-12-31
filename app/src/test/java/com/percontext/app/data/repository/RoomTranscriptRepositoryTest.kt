package com.percontext.app.data.repository

import com.percontext.app.data.db.TranscriptDao
import com.percontext.app.data.db.TranscriptEntity
import com.percontext.app.data.db.TranscriptSegmentEntity
import com.percontext.app.domain.asr.TranscriptResult
import com.percontext.app.domain.asr.TranscriptSegment
import com.percontext.app.domain.asr.TranscriptionRequest
import com.percontext.app.domain.model.TranscriptStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomTranscriptRepositoryTest {
    private val request = TranscriptionRequest("record_1", "job")

    @Test
    fun `queue request is accepted only while status is requestable`() = runTest {
        val dao = FakeTranscriptDao()
        val repository = RoomTranscriptRepository(dao)

        assertTrue(repository.queueIfRequestable(request))
        assertFalse(repository.queueIfRequestable(request))
        assertEquals("QUEUED", dao.status)
    }

    @Test
    fun `successful snapshot cannot be queued again`() = runTest {
        val dao = FakeTranscriptDao()
        val repository = RoomTranscriptRepository(dao)
        assertTrue(repository.queueIfRequestable(request))
        assertTrue(repository.setStatus(request, TranscriptStatus.SUCCEEDED))

        assertFalse(repository.queueIfRequestable(request))
        assertFalse(repository.cancelIfActive(request.recordId))
        assertFalse(repository.setStatus(request, TranscriptStatus.NOT_REQUESTED))
        assertEquals("SUCCEEDED", dao.status)
    }

    @Test
    fun `late cleanup and results from cancelled work never alter a retry`() = runTest {
        val dao = FakeTranscriptDao()
        val repository = RoomTranscriptRepository(dao)
        val retry = request.copy(requestId = "retry")
        assertTrue(repository.queueIfRequestable(request))
        assertTrue(repository.setStatus(request, TranscriptStatus.PROCESSING))
        assertTrue(repository.cancelIfActive(request.recordId))
        assertTrue(repository.queueIfRequestable(retry))
        assertFalse(repository.setStatus(request, TranscriptStatus.NOT_REQUESTED))
        assertFalse(repository.setStatus(request, TranscriptStatus.FAILED))
        repository.saveSuccessful(request, result("迟到的结果"))
        assertEquals("QUEUED", dao.status)
        assertEquals(null, dao.transcript)

        assertTrue(repository.setStatus(retry, TranscriptStatus.PROCESSING))
        repository.saveSuccessful(retry, result("新结果"))

        assertFalse(repository.setStatus(request, TranscriptStatus.NOT_REQUESTED))
        assertEquals("SUCCEEDED", dao.status)
        assertEquals("新结果", dao.transcript?.rawText)
    }

    @Test
    fun `only valid speech repairs a migrated empty transcript in place`() = runTest {
        for (text in listOf("。", "  ")) {
            val dao = FakeTranscriptDao()
            dao.status = "NO_SPEECH"
            dao.transcript = TranscriptEntity("legacy", "record_1", text, "zh", "old", "old", 1L, 2L)
            dao.segments = listOf(TranscriptSegmentEntity("legacy_0", "legacy", 0, 1L, 2L, text))
            val repository = RoomTranscriptRepository(dao, clock = { 20L })
            assertTrue(repository.queueIfRequestable(request))
            assertTrue(repository.setStatus(request, TranscriptStatus.PROCESSING))
            assertTrue(runCatching { repository.saveSuccessful(request, result("！")) }.isFailure)
            assertEquals(text, dao.transcript?.rawText)
            assertEquals(text, dao.segments.single().text)

            repository.saveSuccessful(request, result("好"))

            assertEquals("legacy", dao.transcript?.id)
            assertEquals(1L, dao.transcript?.createdAtMillis)
            assertEquals(20L, dao.transcript?.updatedAtMillis)
            assertEquals("好", dao.transcript?.rawText)
            assertEquals("好", dao.segments.single().text)
            assertEquals("legacy", dao.segments.single().transcriptId)
            assertEquals("SUCCEEDED", dao.status)
        }
    }

    private fun result(text: String) = TranscriptResult(
        text, "zh", listOf(TranscriptSegment(1L, 10L, text)), "sherpa-onnx", "sensevoice",
    )

    @Test
    fun `successful result maps text metadata segments and status`() = runTest {
        val dao = FakeTranscriptDao()
        val repository = RoomTranscriptRepository(dao, clock = { 100L })

        assertTrue(repository.queueIfRequestable(request))
        assertTrue(repository.setStatus(request, TranscriptStatus.PROCESSING))
        repository.saveSuccessful(
            request = request,
            result = TranscriptResult(
                text = "测试文本",
                language = "zh",
                segments = listOf(TranscriptSegment(10L, 20L, "测")),
                provider = "sherpa-onnx",
                model = "sensevoice-int8-2024-07-17",
            ),
        )

        assertEquals("SUCCEEDED", dao.status)
        assertEquals("测试文本", dao.transcript?.rawText)
        assertEquals("zh", dao.transcript?.language)
        assertEquals(10L, dao.segments.single().startMillis)
        assertEquals("测", dao.segments.single().text)
    }

    @Test
    fun `later successful result cannot overwrite the first snapshot`() = runTest {
        val dao = FakeTranscriptDao()
        val repository = RoomTranscriptRepository(dao, clock = { 100L })
        val first = TranscriptResult(
            text = "第一版",
            language = "zh",
            segments = listOf(TranscriptSegment(10L, 20L, "第一段")),
            provider = "sherpa-onnx",
            model = "sensevoice-int8-2024-07-17",
        )
        assertTrue(repository.queueIfRequestable(request))
        repository.saveSuccessful(request, first)

        repository.saveSuccessful(
            request = request,
            result = TranscriptResult(
                text = "第二版",
                language = "en",
                segments = listOf(TranscriptSegment(30L, 40L, "replacement")),
                provider = "replacement-provider",
                model = "replacement-model",
            ),
        )

        assertEquals("第一版", dao.transcript?.rawText)
        assertEquals("zh", dao.transcript?.language)
        assertEquals("sherpa-onnx", dao.transcript?.provider)
        assertEquals("sensevoice-int8-2024-07-17", dao.transcript?.model)
        assertEquals(listOf("第一段"), dao.segments.map { it.text })
        assertEquals("SUCCEEDED", dao.status)
    }
}

private class FakeTranscriptDao : TranscriptDao {
    var status: String = "NOT_REQUESTED"
    private var activeId: String? = null
    var transcript: TranscriptEntity? = null
    var segments: List<TranscriptSegmentEntity> = emptyList()

    override suspend fun queueIfRequestable(recordId: String, requestId: String): Int {
        if (recordId != "record_1" || status !in setOf("NOT_REQUESTED", "FAILED", "NO_SPEECH")) return 0
        activeId = requestId
        status = "QUEUED"
        return 1
    }

    override suspend fun cancelIfActive(recordId: String): Int =
        updateStatus(recordId, activeId, "NOT_REQUESTED")

    override suspend fun updateStatus(recordId: String, requestId: String?, status: String): Int {
        if (this.status !in setOf("QUEUED", "PROCESSING") || recordId != "record_1" || activeId != requestId) return 0
        this.status = status
        if (status !in setOf("QUEUED", "PROCESSING")) activeId = null
        return 1
    }

    override suspend fun insertTranscript(transcript: TranscriptEntity) {
        check(this.transcript == null)
        this.transcript = transcript
    }

    override suspend fun updateTranscript(transcript: TranscriptEntity): Int {
        if (this.transcript?.id != transcript.id) return 0
        this.transcript = transcript
        return 1
    }

    override suspend fun deleteSegments(transcriptId: String) {
        segments = segments.filterNot { it.transcriptId == transcriptId }
    }

    override suspend fun insertSegments(segments: List<TranscriptSegmentEntity>) {
        this.segments += segments
    }

    override suspend fun findByRecordId(recordId: String): TranscriptEntity? =
        transcript?.takeIf { it.recordId == recordId }

    override suspend fun findSegments(transcriptId: String): List<TranscriptSegmentEntity> =
        segments.filter { it.transcriptId == transcriptId }
}
