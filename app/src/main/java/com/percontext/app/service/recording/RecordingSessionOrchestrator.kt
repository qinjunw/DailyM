package com.percontext.app.service.recording

import com.percontext.app.data.file.PendingAudioRecording
import com.percontext.app.domain.recording.RecordingEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal interface RecordingEngine {
    val failed: Deferred<Unit>

    fun prepare() = Unit

    fun start()

    suspend fun stop()

    fun release()
}

internal class RecordingSessionOrchestrator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val createTarget: () -> PendingAudioRecording,
    private val createEngine: (PendingAudioRecording) -> RecordingEngine,
    private val persistStoppedRecording: suspend (PendingAudioRecording, Long, Long) -> CompletedRecordingWriteResult,
    private val onEvent: (RecordingEvent) -> Unit,
) {
    private val stopRequested = CompletableDeferred<Long>()

    fun start() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                val outcome = record()
                stopRequested.cancel()
                onEvent(outcome)
            }
        }
    }

    fun requestStop(stoppedAtMillis: Long) = stopRequested.complete(stoppedAtMillis)

    private suspend fun record(): RecordingEvent {
        val active = try {
            withContext(ioDispatcher) { open() }
        } catch (error: Throwable) {
            return RecordingEvent.Failed(error.toUserSafeRecordingError())
        } ?: return RecordingEvent.Failed("录音未开始")

        if (!stopRequested.isCompleted && !active.engine.failed.isCompleted) {
            onEvent(RecordingEvent.Started(active.startedAtMillis))
        }
        val stoppedAt = select<Long?> {
            active.engine.failed.onAwait { null }
            stopRequested.onAwait { it }
        }
        stopRequested.cancel()
        onEvent(RecordingEvent.StopRequested)
        return withContext(ioDispatcher) { active.finish(stoppedAt) }
    }

    private suspend fun open(): ActiveRecording? {
        if (stopRequested.isCompleted) return null
        val target = createTarget()
        var engine: RecordingEngine? = null
        var started = false
        try {
            if (stopRequested.isCompleted) return null
            engine = createEngine(target)
            engine.prepare()
            if (stopRequested.isCompleted) return null
            engine.start()
            started = true
            return ActiveRecording(target, engine, System.currentTimeMillis())
        } finally {
            if (!started) {
                runCatching { engine?.release() }
                target.discardIncomplete()
            }
        }
    }

    private suspend fun ActiveRecording.finish(stoppedAt: Long?): RecordingEvent {
        val completedAt = try {
            stoppedAt?.also { engine.stop() }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { engine.release() }
        }
        if (completedAt == null || engine.failed.isCompleted) {
            target.discardIncomplete()
            return RecordingEvent.Failed("录音未能正常结束，请重新录音")
        }

        val result = runCatching { persistStoppedRecording(target, startedAtMillis, completedAt) }
            .getOrDefault(CompletedRecordingWriteResult.Unconfirmed)
        return when (result) {
            CompletedRecordingWriteResult.Stored -> RecordingEvent.Stored
            CompletedRecordingWriteResult.Pending -> RecordingEvent.SavePending
            CompletedRecordingWriteResult.Unconfirmed -> RecordingEvent.Failed("无法确认录音是否已保存")
        }
    }

    private suspend fun PendingAudioRecording.discardIncomplete() {
        runCatching {
            withTimeout(20_000L) { runInterruptible { discard() } }
        }
    }

    private data class ActiveRecording(
        val target: PendingAudioRecording,
        val engine: RecordingEngine,
        val startedAtMillis: Long,
    )
}

internal fun Throwable.toUserSafeRecordingError(): String = when (this) {
    is SecurityException -> "没有麦克风权限，无法开始录音"
    is IllegalStateException -> "麦克风当前不可用"
    else -> "无法开始录音，请稍后重试"
}
