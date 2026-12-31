package com.percontext.app.domain.asr

import com.percontext.app.domain.recording.RecordingSession
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class SingleSessionAsrProvider<S : AutoCloseable>(
    private val recordingSession: StateFlow<RecordingSession>,
    private val openSession: () -> S,
    private val recognize: suspend (S, String) -> TranscriptResult,
) : AsrProvider {
    private val sessionMutex = Mutex()
    private val requests = AtomicInteger()
    private var session: S? = null

    override suspend fun transcribe(
        audioLocation: String,
        onReady: suspend () -> Unit,
    ): TranscriptResult {
        requests.incrementAndGet()
        try {
            return sessionMutex.withLock {
                try {
                    val active = acquireSession()
                    onReady()
                    currentCoroutineContext().ensureActive()
                    recognize(active, audioLocation)
                } catch (failure: Throwable) {
                    closeSession()
                    throw failure
                }
            }
        } finally {
            if (requests.decrementAndGet() == 0 && sessionMutex.tryLock()) {
                try {
                    closeSession()
                } finally {
                    sessionMutex.unlock()
                }
            }
        }
    }

    private suspend fun acquireSession(): S {
        while (true) {
            if (!recordingSession.value.allowsAsrStart()) {
                closeSession()
                recordingSession.first(RecordingSession::allowsAsrStart)
            }
            currentCoroutineContext().ensureActive()
            val active = session ?: openSession().also { session = it }
            currentCoroutineContext().ensureActive()
            if (recordingSession.value.allowsAsrStart()) return active
        }
    }

    private fun closeSession() {
        val active = session ?: return
        session = null
        active.close()
    }
}

private fun RecordingSession.allowsAsrStart(): Boolean =
    this == RecordingSession.Idle || this is RecordingSession.Failed
