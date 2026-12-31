package com.percontext.app.domain.asr

import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.repository.TranscriptRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestTranscriptionUseCaseTest {
    @Test
    fun `request persists queued before starting new work`() = runTest {
        val transcripts = RequestTranscriptRepository()
        val scheduler = RequestScheduler()
        val request = RequestTranscriptionUseCase(transcripts, scheduler)

        val started = request(RECORD_ID)

        assertTrue(started)
        assertEquals(listOf(TranscriptStatus.QUEUED), transcripts.statuses)
        assertEquals(listOf(RECORD_ID), scheduler.requests.map { it.recordId })
        assertEquals(transcripts.active, scheduler.requests.single())
        assertTrue(scheduler.requests.single().requestId != null)
    }

    @Test
    fun `cancelling a queued request lets a new request run under a different id`() = runTest {
        val transcripts = RequestTranscriptRepository()
        val scheduler = RequestScheduler()
        val request = RequestTranscriptionUseCase(transcripts, scheduler)

        assertTrue(request(RECORD_ID))
        assertTrue(request.cancel(RECORD_ID))
        assertFalse(request.cancel(RECORD_ID))
        assertEquals(listOf(RECORD_ID), scheduler.cancellations)
        assertEquals(TranscriptStatus.NOT_REQUESTED, transcripts.statuses.last())
        assertTrue(request(RECORD_ID))
        assertEquals(2, scheduler.requests.map { it.requestId }.distinct().size)
    }

    @Test
    fun `retry cannot be cancelled by cancellation still reaching WorkManager`() = runTest {
        val release = CompletableDeferred<Unit>()
        val scheduler = RequestScheduler(onCancel = { release.await() })
        val request = RequestTranscriptionUseCase(RequestTranscriptRepository(), scheduler)
        assertTrue(request(RECORD_ID))

        val cancel = async { request.cancel(RECORD_ID) }
        yield()
        val retry = async { request(RECORD_ID) }
        yield()
        assertEquals(1, scheduler.requests.size)
        release.complete(Unit)
        assertTrue(cancel.await())
        assertTrue(retry.await())
        assertEquals(2, scheduler.requests.size)
    }

    @Test
    fun `enqueue failure marks request failed instead of leaving queued`() = runTest {
        val transcripts = RequestTranscriptRepository()
        val scheduler = RequestScheduler(failure = IllegalStateException("enqueue failed"))
        val request = RequestTranscriptionUseCase(transcripts, scheduler)

        val result = runCatching { request(RECORD_ID) }

        assertTrue(result.isFailure)
        assertEquals(
            listOf(TranscriptStatus.QUEUED, TranscriptStatus.FAILED),
            transcripts.statuses,
        )
    }

    @Test
    fun `enqueue cancellation marks request failed and propagates`() = runTest {
        val transcripts = RequestTranscriptRepository()
        val scheduler = RequestScheduler(failure = CancellationException("cancelled"))
        val request = RequestTranscriptionUseCase(transcripts, scheduler)

        val failure = runCatching { request(RECORD_ID) }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals(
            listOf(TranscriptStatus.QUEUED, TranscriptStatus.FAILED),
            transcripts.statuses,
        )
    }

    @Test
    fun `request already active does not enqueue a second work item`() = runTest {
        val transcripts = RequestTranscriptRepository()
        val scheduler = RequestScheduler()
        val request = RequestTranscriptionUseCase(transcripts, scheduler)

        val firstStarted = request(RECORD_ID)
        val secondStarted = request(RECORD_ID)

        assertTrue(firstStarted)
        assertFalse(secondStarted)
        assertEquals(1, scheduler.requests.size)
    }

    private companion object {
        const val RECORD_ID = "record_1"
    }
}

private class RequestScheduler(
    private val failure: Throwable? = null,
    private val onCancel: suspend () -> Unit = {},
) : TranscriptionScheduler {
    val requests = mutableListOf<TranscriptionRequest>()
    val cancellations = mutableListOf<String>()

    override suspend fun enqueue(request: TranscriptionRequest) {
        requests += request
        failure?.let { throw it }
    }

    override suspend fun cancel(recordId: String) {
        cancellations += recordId
        onCancel()
    }
}

private class RequestTranscriptRepository : TranscriptRepository {
    val statuses = mutableListOf<TranscriptStatus>()
    var active: TranscriptionRequest? = null

    override suspend fun queueIfRequestable(request: TranscriptionRequest): Boolean {
        if (active != null) return false
        active = request
        statuses += TranscriptStatus.QUEUED
        return true
    }

    override suspend fun cancelIfActive(recordId: String): Boolean {
        if (active?.recordId != recordId) return false
        active = null
        statuses += TranscriptStatus.NOT_REQUESTED
        return true
    }

    override suspend fun setStatus(request: TranscriptionRequest, status: TranscriptStatus): Boolean {
        if (request != active) return false
        statuses += status
        return true
    }

    override suspend fun saveSuccessful(request: TranscriptionRequest, result: TranscriptResult) = Unit
}
