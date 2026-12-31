package com.percontext.app.service.recording

import com.percontext.app.data.file.PendingAudioRecording
import com.percontext.app.domain.recording.RecordingEvent
import com.percontext.app.domain.recording.RecordingSession
import java.io.FileDescriptor
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingSessionOrchestratorTest {
    @Test
    fun `PCM failure without a stop releases and discards incomplete audio once`() = runTest {
        val engine = FakeRecordingEngine()
        val fixture = SessionFixture(this, engine)
        fixture.session.start()
        engine.fail()

        assertFalse(fixture.session.requestStop(2_000L))
        assertEquals(0, engine.stopCount)
        assertEquals(1, engine.releaseCount)
        fixture.assertFailedCapture()
    }

    @Test
    fun `PCM failure before startup returns cannot leave a stale recording`() = runTest {
        val engine = FakeRecordingEngine().apply { fail() }
        val fixture = SessionFixture(this, engine)
        fixture.session.start()

        assertFalse(fixture.session.requestStop(2_000L))
        assertEquals(1, engine.releaseCount)
        fixture.assertFailedCapture()
    }

    @Test
    fun `stop failure never registers an incomplete recording`() = runTest {
        val engine = FakeRecordingEngine(stop = { error("failed to finalize") })
        val fixture = SessionFixture(this, engine)
        fixture.session.start()

        assertTrue(fixture.session.requestStop(2_000L))
        engine.fail()

        assertEquals(1, engine.stopCount)
        assertEquals(1, engine.releaseCount)
        fixture.assertFailedCapture()
    }

    @Test
    fun `engine failure during stop must not be reported as a saved recording`() = runTest {
        lateinit var engine: FakeRecordingEngine
        engine = FakeRecordingEngine(stop = { engine.fail() })
        val fixture = SessionFixture(this, engine)
        fixture.session.start()
        assertTrue(fixture.session.requestStop(2_000L))

        assertEquals(1, engine.stopCount)
        assertEquals(1, engine.releaseCount)
        fixture.assertFailedCapture()
    }

    @Test
    fun `notification stop and repeated stop use one completed file and the first timestamp`() = runTest {
        val engine = FakeRecordingEngine()
        val fixture = SessionFixture(this, engine)
        fixture.session.start()

        assertTrue(fixture.session.requestStop(2_000L))
        assertFalse(fixture.session.requestStop(3_000L))

        assertEquals(1, engine.stopCount)
        assertEquals(1, engine.releaseCount)
        assertEquals(listOf(2_000L), fixture.savedAt)
        assertEquals(1, fixture.target.publishCount)
        assertEquals(0, fixture.target.discardCount)
        assertEquals(RecordingSession.Idle, fixture.store.session.value)
        assertEquals(RecordingEvent.Stored, fixture.events.last())
    }

    @Test
    fun `persistence exception after successful stop keeps completed audio`() = runTest {
        val fixture = SessionFixture(this, persist = { error("save interrupted") })
        fixture.session.start()
        fixture.session.requestStop(2_000L)

        assertEquals(0, fixture.target.discardCount)
        assertEquals(RecordingEvent.Failed("无法确认录音是否已保存"), fixture.events.last())
    }

    @Test
    fun `pending save never reports a stored recording`() = runTest {
        val fixture = SessionFixture(this, persist = { CompletedRecordingWriteResult.Pending })
        fixture.session.start()
        fixture.session.requestStop(2_000L)

        assertEquals(0, fixture.target.discardCount)
        assertEquals(RecordingEvent.SavePending, fixture.events.last())
        assertEquals(RecordingSession.Idle, fixture.store.session.value)
    }

    @Test
    fun `prepare failure releases the recorder and deletes only the unused target`() = runTest {
        val engine = FakeRecordingEngine(prepare = { error("prepare failed") })
        val fixture = SessionFixture(this, engine)
        fixture.session.start()

        assertEquals(0, engine.startCount)
        assertEquals(0, engine.stopCount)
        assertEquals(1, engine.releaseCount)
        fixture.assertFailedCapture()
    }

    @Test
    fun `destroy during prepare prevents start and still releases the recorder`() = runTest {
        lateinit var fixture: SessionFixture
        val engine = FakeRecordingEngine(prepare = {
            fixture.session.requestStop(2_000L)
            fixture.scope.cancel()
        })
        fixture = SessionFixture(this, engine)
        fixture.session.start()

        assertEquals(0, engine.startCount)
        assertEquals(0, engine.stopCount)
        assertEquals(1, engine.releaseCount)
        fixture.assertFailedCapture()
    }

    @Test
    fun `destroy during start stops the newly opened recorder without announcing a stale start`() = runTest {
        lateinit var fixture: SessionFixture
        val engine = FakeRecordingEngine(start = {
            fixture.session.requestStop(2_000L)
            fixture.scope.cancel()
        })
        fixture = SessionFixture(this, engine)
        fixture.session.start()

        assertEquals(1, engine.startCount)
        assertEquals(1, engine.stopCount)
        assertEquals(1, engine.releaseCount)
        assertEquals(1, fixture.target.publishCount)
        assertEquals(listOf(RecordingEvent.StopRequested, RecordingEvent.Stored), fixture.events)
        assertEquals(RecordingSession.Idle, fixture.store.session.value)
    }

    @Test
    fun `cancellation while stopping cannot interrupt settlement or cleanup`() = runTest {
        for (failure in listOf(false, true)) {
            val allowStop = CompletableDeferred<Unit>()
            val engine = FakeRecordingEngine(stop = {
                allowStop.await()
                if (failure) error("stop failed")
            })
            val fixture = SessionFixture(this, engine)
            fixture.session.start()
            fixture.session.requestStop(2_000L)
            assertEquals(RecordingSession.Stopping, fixture.store.session.value)
            fixture.scope.cancel()
            assertFalse(fixture.session.requestStop(3_000L))
            allowStop.complete(Unit)

            assertEquals(1, engine.stopCount)
            assertEquals(1, engine.releaseCount)
            if (failure) {
                fixture.assertFailedCapture()
            } else {
                assertEquals(1, fixture.target.publishCount)
                assertEquals(0, fixture.target.discardCount)
                assertEquals(RecordingSession.Idle, fixture.store.session.value)
            }
        }
    }

    @Test
    fun `permanently blocking native shutdown reaches one failed outcome after logical timeout`() = runTest {
        val engine = PermanentlyBlockingNativeEngine()
        val fixture = SessionFixture(this, engine)
        fixture.session.start()
        assertTrue(fixture.session.requestStop(2_000L))
        assertFalse(fixture.session.requestStop(2_000L))

        assertTrue(engine.stopEntered.await(1, TimeUnit.SECONDS))
        assertTrue(engine.releaseEntered.await(1, TimeUnit.SECONDS))
        assertEquals(1, engine.stopCount)
        assertEquals(1, engine.releaseCount)
        assertEquals(1, engine.nativeStopCount.get())
        assertEquals(1, engine.nativeReleaseCount.get())
        fixture.assertFailedCapture()
    }

    @Test
    fun `recorder operations serialize off main and settlement returns to the service thread`() = runBlocking {
        val service = Executors.newSingleThreadExecutor { Thread(it, "service-main") }.asCoroutineDispatcher()
        val io = Executors.newSingleThreadExecutor { Thread(it, "recorder-io") }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + service)
        val calls = ConcurrentLinkedQueue<String>()
        fun log(action: String) {
            calls += "$action@${Thread.currentThread().name.substringBefore(" @")}"
        }
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<RecordingEvent>()
        val session = RecordingSessionOrchestrator(
            scope = scope,
            ioDispatcher = io,
            createTarget = {
                log("target")
                FakePendingRecording()
            },
            createEngine = {
                log("recorder")
                object : RecordingEngine {
                    override val failed = CompletableDeferred<Unit>()
                    override fun prepare() = log("prepare")
                    override fun start() = log("start")
                    override suspend fun stop() = log("stop")
                    override fun release() = log("release")
                }
            },
            persistStoppedRecording = { _, _, _ ->
                log("save")
                CompletedRecordingWriteResult.Stored
            },
            onEvent = { event ->
                when (event) {
                    is RecordingEvent.Started -> {
                        log("started")
                        started.complete(Unit)
                    }
                    RecordingEvent.StopRequested -> log("stopping")
                    else -> {
                        log("finished")
                        finished.complete(event)
                    }
                }
            },
        )
        try {
            withContext(service) { session.start() }
            withTimeout(5_000L) { started.await() }
            withContext(service) { session.requestStop(2_000L) }
            assertEquals(RecordingEvent.Stored, withTimeout(5_000L) { finished.await() })
            assertEquals(
                listOf(
                    "target@recorder-io", "recorder@recorder-io", "prepare@recorder-io", "start@recorder-io",
                    "started@service-main", "stopping@service-main", "stop@recorder-io", "release@recorder-io",
                    "save@recorder-io", "finished@service-main",
                ),
                calls.toList(),
            )
        } finally {
            scope.cancel()
            service.close()
            io.close()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class SessionFixture(
    test: TestScope,
    engine: RecordingEngine = FakeRecordingEngine(),
    persist: (PendingAudioRecording) -> CompletedRecordingWriteResult = { target ->
        target.publish()
        CompletedRecordingWriteResult.Stored
    },
) {
    private val dispatcher = UnconfinedTestDispatcher(test.testScheduler)
    val scope = CoroutineScope(test.backgroundScope.coroutineContext + SupervisorJob() + dispatcher)
    val target = FakePendingRecording()
    val store = RecordingSessionStore().apply { dispatch(RecordingEvent.StartRequested) }
    val events = mutableListOf<RecordingEvent>()
    val savedAt = mutableListOf<Long>()
    val session = RecordingSessionOrchestrator(
        scope = scope,
        ioDispatcher = dispatcher,
        createTarget = { target },
        createEngine = { engine },
        persistStoppedRecording = { pending, _, stoppedAt ->
            savedAt += stoppedAt
            persist(pending)
        },
        onEvent = { event ->
            events += event
            store.dispatch(event)
        },
    )

    fun assertFailedCapture() {
        assertTrue(savedAt.isEmpty())
        assertEquals(0, target.publishCount)
        assertEquals(1, target.discardCount)
        assertEquals(1, events.count { it is RecordingEvent.Failed })
        assertTrue(store.session.value is RecordingSession.Failed)
    }
}

private class FakeRecordingEngine(
    private val prepare: () -> Unit = {},
    private val start: () -> Unit = {},
    private val stop: suspend () -> Unit = {},
) : RecordingEngine {
    override val failed = CompletableDeferred<Unit>()
    var startCount = 0
    var stopCount = 0
    var releaseCount = 0

    override fun prepare() = prepare.invoke()

    override fun start() {
        startCount++
        start.invoke()
    }

    override suspend fun stop() {
        stopCount++
        stop.invoke()
    }

    override fun release() {
        releaseCount++
    }

    fun fail() {
        failed.complete(Unit)
    }
}

private class PermanentlyBlockingNativeEngine : RecordingEngine {
    override val failed = CompletableDeferred<Unit>()
    val stopEntered = CountDownLatch(1)
    val releaseEntered = CountDownLatch(1)
    val nativeStopCount = AtomicInteger()
    val nativeReleaseCount = AtomicInteger()
    private val shutdown = PcmInputShutdownRequester(
        stopInput = permanentlyBlocking(nativeStopCount, stopEntered),
        releaseInput = permanentlyBlocking(nativeReleaseCount, releaseEntered),
    )
    var stopCount = 0
    var releaseCount = 0

    override fun start() = Unit

    override suspend fun stop() {
        stopCount += 1
        PcmCaptureStopCoordinator(
            requestStop = shutdown::requestStop,
            awaitCompletion = { false },
            forceRelease = shutdown::requestRelease,
            relinquishOwnership = {},
            gracefulTimeoutMillis = 0L,
            forcedTimeoutMillis = 0L,
        ).stop()
    }

    override fun release() {
        releaseCount += 1
        shutdown.requestStop()
        shutdown.requestRelease()
    }

    private fun permanentlyBlocking(
        count: AtomicInteger,
        entered: CountDownLatch,
    ): () -> Unit = {
        count.incrementAndGet()
        entered.countDown()
        while (true) {
            try {
                CountDownLatch(1).await()
            } catch (_: InterruptedException) {
                // Simulate a native call that never returns and ignores interruption.
            }
        }
    }
}

private class FakePendingRecording : PendingAudioRecording {
    override val recordId = "record_test"
    override val audioLocation = "content://record_test"
    override val fileDescriptor = FileDescriptor()
    var publishCount = 0
    var discardCount = 0

    override fun publish() {
        publishCount += 1
    }

    override fun discard() {
        discardCount += 1
    }
}
