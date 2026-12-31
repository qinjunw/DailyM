package com.percontext.app.domain.asr

import com.percontext.app.domain.recording.RecordingSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class SingleSessionAsrProvider<S : AutoCloseable>(
    private val recordingSession: StateFlow<RecordingSession>,
    private val openSession: () -> S,
    private val idleScope: CoroutineScope,
    private val recognize: suspend (String, suspend () -> S) -> TranscriptResult,
) : AsrProvider {
    private val transcriptionMutex = Mutex()
    private val sessionMutex = Mutex()
    private var idleRelease: Job? = null
    private var session: S? = null

    override suspend fun transcribe(
        audioLocation: String,
        onReady: suspend () -> Unit,
    ): TranscriptResult = transcriptionMutex.withLock {
        var holdsSessionLock = false

        suspend fun claimSession() {
            if (holdsSessionLock) return
            sessionMutex.lock()
            holdsSessionLock = true
            cancelIdleRelease()
        }

        try {
            recordingSession.first(RecordingSession::allowsAsrStart)
            var active: S? = null
            val result = recognize(audioLocation) {
                claimSession()
                active ?: acquireSession().also {
                    onReady()
                    currentCoroutineContext().ensureActive()
                    active = it
                }
            }
            currentCoroutineContext().ensureActive()
            check(active != null) { "Recognition returned a result without starting a session" }
            scheduleIdleRelease()
            result
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                claimSession()
                closeSession()
            }
            throw failure
        } finally {
            if (holdsSessionLock) sessionMutex.unlock()
        }
    }

    fun releaseIdleSession() {
        idleScope.launch {
            sessionMutex.withLock {
                cancelIdleRelease()
                closeSession()
            }
        }
    }

    private fun scheduleIdleRelease() {
        idleRelease = idleScope.launch {
            withTimeoutOrNull(IDLE_TIMEOUT_MILLIS) {
                recordingSession.first { !it.allowsAsrStart() }
            }
            sessionMutex.withLock {
                ensureActive()
                idleRelease = null
                closeSession()
            }
        }
    }

    private fun cancelIdleRelease() {
        idleRelease?.cancel()
        idleRelease = null
    }

    private suspend fun awaitRecordingIdle() {
        if (!recordingSession.value.allowsAsrStart()) {
            closeSession()
            recordingSession.first(RecordingSession::allowsAsrStart)
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun acquireSession(): S {
        while (true) {
            awaitRecordingIdle()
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

    private companion object {
        const val IDLE_TIMEOUT_MILLIS = 10_000L
    }
}

private fun RecordingSession.allowsAsrStart(): Boolean =
    this == RecordingSession.Idle || this is RecordingSession.Failed
