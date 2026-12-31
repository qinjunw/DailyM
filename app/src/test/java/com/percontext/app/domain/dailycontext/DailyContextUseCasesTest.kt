package com.percontext.app.domain.dailycontext

import com.percontext.app.domain.dailycontext.DailyContextRequestResult.ConfirmationRequired
import com.percontext.app.domain.llm.LlmConnection
import com.percontext.app.domain.llm.LlmProvider
import com.percontext.app.domain.llm.LlmResponse
import com.percontext.app.domain.llm.LlmSettings
import com.percontext.app.domain.llm.LlmSettingsRepository
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyContextUseCasesTest {
    @Test
    fun `request requires transcripts and a locally stored key before enqueue`() = runTest {
        val contextRepository = FakeDailyContextRepository()
        val sourceRepository = FakeSourceRepository(emptyList())
        val settingsRepository = FakeSettingsRepository(hasKey = false)
        var enqueued = 0
        val useCase = RequestDailyContextUseCase(
            contextRepository,
            sourceRepository,
            settingsRepository,
            scheduler = DailyContextScheduler { enqueued++ },
            clock = { 10L },
        )

        assertEquals(
            DailyContextRequestResult.NO_TRANSCRIPTS,
            useCase(DAY, ZONE, selection()),
        )

        sourceRepository.sources = listOf(source())
        assertEquals(
            DailyContextRequestResult.MISSING_API_KEY,
            useCase(DAY, ZONE, selection()),
        )
        assertEquals(0, enqueued)
        assertNull(contextRepository.value)
    }

    @Test
    fun `request marks queued before scheduling once`() = runTest {
        val contextRepository = FakeDailyContextRepository()
        val sourceRepository = FakeSourceRepository(listOf(source()))
        val settingsRepository = FakeSettingsRepository(hasKey = true)
        var enqueued = 0
        val useCase = RequestDailyContextUseCase(
            contextRepository,
            sourceRepository,
            settingsRepository,
            scheduler = DailyContextScheduler { enqueued++ },
            clock = { 10L },
        )

        assertEquals(
            DailyContextRequestResult.QUEUED,
            useCase(DAY, ZONE, selection()),
        )
        assertEquals(
            DailyContextRequestResult.ALREADY_RUNNING,
            useCase(DAY, ZONE, selection()),
        )
        assertEquals(1, enqueued)
        assertEquals(DailyContextStatus.QUEUED, contextRepository.value?.status)
    }

    @Test
    fun `changed sources require confirmation before replacing a successful context`() = runTest {
        val previousSources = listOf(source(recordId = "record_old"))
        val contextRepository = FakeDailyContextRepository(
            initial = dailyContext(
                DailyContextContent(
                    title = "旧回顾",
                    summary = "继续保留",
                    topics = emptyList(),
                    ideas = emptyList(),
                    questions = emptyList(),
                    decisions = emptyList(),
                    todos = emptyList(),
                ),
            ).copy(inputFingerprint = dailyContextInputFingerprint(previousSources)),
        )
        val sourceRepository = FakeSourceRepository(listOf(source(recordId = "record_new")))
        var enqueued = 0
        val useCase = RequestDailyContextUseCase(
            contextRepository,
            sourceRepository,
            FakeSettingsRepository(hasKey = true),
            scheduler = DailyContextScheduler { enqueued++ },
        )

        val confirmation = useCase(DAY, ZONE, selection("record_new")) as ConfirmationRequired
        assertEquals(DailyContextStatus.SUCCEEDED, contextRepository.value?.status)
        assertEquals(0, enqueued)

        assertEquals(
            DailyContextRequestResult.QUEUED,
            useCase("2026-08-27", "Asia/Hong_Kong", confirmation.scope),
        )
        assertEquals(1, enqueued)
    }

    @Test
    fun `deleting all sources leaves the successful context intact`() = runTest {
        val previousSources = listOf(source(recordId = "record_deleted"))
        val previous = dailyContext(
            DailyContextContent(
                title = "删除前的回顾",
                summary = "不能消失",
                topics = emptyList(),
                ideas = emptyList(),
                questions = emptyList(),
                decisions = emptyList(),
                todos = emptyList(),
            ),
        ).copy(inputFingerprint = dailyContextInputFingerprint(previousSources))
        val contextRepository = FakeDailyContextRepository(initial = previous)
        val useCase = RequestDailyContextUseCase(
            contextRepository,
            FakeSourceRepository(emptyList()),
            FakeSettingsRepository(hasKey = true),
            scheduler = DailyContextScheduler { error("must not enqueue") },
        )

        assertEquals(
            DailyContextRequestResult.NO_TRANSCRIPTS,
            useCase(DAY, ZONE, selection()),
        )
        assertEquals(previous.content, contextRepository.value?.content)
        assertEquals(DailyContextStatus.SUCCEEDED, contextRepository.value?.status)
    }

    @Test
    fun `generation saves validated content and ordered sources`() = runTest {
        val contextRepository = FakeDailyContextRepository()
        val later = source(recordId = "later", time = 20L)
        val earlier = source(recordId = "earlier", time = 10L)
        val sourceRepository = FakeSourceRepository(listOf(later, earlier))
        val provider = LlmProvider { _, _ ->
            LlmResponse(
                content = COMPLETE_JSON,
                providerId = "deepseek",
                model = "deepseek-v4-flash",
            )
        }
        val useCase = GenerateDailyContextUseCase(
            contextRepository,
            sourceRepository,
            provider,
            FakeSettingsRepository(hasKey = true),
            clock = { 100L },
        )

        useCase(contextRepository.queue(scope(listOf(earlier, later))))

        assertEquals(DailyContextStatus.SUCCEEDED, contextRepository.value?.status)
        assertEquals("当天回顾", contextRepository.value?.content?.title)
        assertEquals(listOf("earlier", "later"), contextRepository.savedSources.map { it.recordId })
        assertEquals(listOf(0, 1), contextRepository.savedSources.map { it.position })
        assertEquals("deepseek-v4-flash", contextRepository.value?.model)
    }

    @Test
    fun `invalid model response marks failure and keeps previous content`() = runTest {
        val previousContent = DailyContextContent(
            title = "旧回顾",
            summary = "保留",
            topics = emptyList(),
            ideas = emptyList(),
            questions = emptyList(),
            decisions = emptyList(),
            todos = emptyList(),
        )
        val contextRepository = FakeDailyContextRepository(
            initial = dailyContext(previousContent),
        )
        val failure = runCatching {
            GenerateDailyContextUseCase(
                contextRepository,
                FakeSourceRepository(listOf(source())),
                LlmProvider { _, _ -> LlmResponse("{}", "deepseek", "deepseek-v4-flash") },
                FakeSettingsRepository(hasKey = true),
                clock = { 100L },
            )(contextRepository.queue())
        }.exceptionOrNull()

        assertTrue(failure is InvalidDailyContextResponseException)
        assertEquals(DailyContextStatus.FAILED, contextRepository.value?.status)
        assertEquals(DailyContextFailureCode.INVALID_RESPONSE, contextRepository.value?.failureCode)
        assertEquals(previousContent, contextRepository.value?.content)
    }

    @Test
    fun `cancelled generation keeps the previous context and can be requested again`() = runTest {
        val sources = listOf(source())
        val previousContent = DailyContextContent(
            title = "旧回顾",
            summary = "继续保留",
            topics = listOf("原主题"),
            ideas = emptyList(),
            questions = emptyList(),
            decisions = emptyList(),
            todos = emptyList(),
        )
        val previousFingerprint = dailyContextInputFingerprint(sources)
        val contextRepository = FakeDailyContextRepository(
            initial = dailyContext(previousContent).copy(inputFingerprint = previousFingerprint),
        )
        val sourceRepository = FakeSourceRepository(sources)
        val providerStarted = CompletableDeferred<Unit>()
        val observedFailure = CompletableDeferred<Throwable>()
        val generation = launch {
            try {
                GenerateDailyContextUseCase(
                    contextRepository,
                    sourceRepository,
                    LlmProvider { _, _ ->
                        providerStarted.complete(Unit)
                        awaitCancellation()
                    },
                    FakeSettingsRepository(hasKey = true),
                    clock = { 100L },
                )(contextRepository.queue())
            } catch (error: Throwable) {
                observedFailure.complete(error)
            }
        }
        providerStarted.await()
        generation.cancel(CancellationException("cancelled"))
        generation.join()
        val cancellation = observedFailure.await()

        assertTrue(cancellation is CancellationException)
        assertEquals("cancelled", cancellation.message)
        assertTrue(generation.isCancelled)
        assertEquals(DailyContextStatus.FAILED, contextRepository.value?.status)
        assertEquals(DailyContextFailureCode.CANCELLED, contextRepository.value?.failureCode)
        assertEquals(previousContent, contextRepository.value?.content)
        assertEquals(previousFingerprint, contextRepository.value?.inputFingerprint)

        var enqueued = 0
        val requestResult = RequestDailyContextUseCase(
            contextRepository,
            sourceRepository,
            FakeSettingsRepository(hasKey = true),
            scheduler = DailyContextScheduler { enqueued++ },
        )(DAY, ZONE, selection())

        assertEquals(DailyContextRequestResult.QUEUED, requestResult)
        assertEquals(1, enqueued)
    }

    @Test
    fun `state cleanup failure does not replace generation cancellation`() = runTest {
        val cleanupFailure = IllegalStateException("cannot persist cancellation")
        val contextRepository = FakeDailyContextRepository(markFailedError = cleanupFailure)
        val providerStarted = CompletableDeferred<Unit>()
        val observedFailure = CompletableDeferred<Throwable>()
        val generation = launch {
            try {
                GenerateDailyContextUseCase(
                    contextRepository,
                    FakeSourceRepository(listOf(source())),
                    LlmProvider { _, _ ->
                        providerStarted.complete(Unit)
                        awaitCancellation()
                    },
                    FakeSettingsRepository(hasKey = true),
                )(contextRepository.queue())
            } catch (error: Throwable) {
                observedFailure.complete(error)
            }
        }
        providerStarted.await()
        generation.cancel(CancellationException("cancelled"))
        generation.join()
        val cancellation = observedFailure.await()

        assertTrue(cancellation is CancellationException)
        assertEquals("cancelled", cancellation.message)
        val suppressed = cancellation.suppressed.single()
        assertTrue(suppressed is IllegalStateException)
        assertEquals(cleanupFailure.message, suppressed.message)
    }

    @Test
    fun queuedRefreshMustNotSendNewTranscriptsOrReplaceThePreviousReview() = runTest {
        val day = "2026-08-27"
        val zone = "Asia/Hong_Kong"
        val start = localDayRange(day, zone).startMillis
        val a = source("A", start + 60_000L).copy(text = "alpha_before_queue")
        val b = source("B", start + 120_000L).copy(text = "beta_after_queue")
        val contexts = FakeDailyContextRepository()
        val sources = FakeSourceRepository(listOf(a))
        val payloads = mutableListOf<String>()
        val settings = FakeSettingsRepository(hasKey = true)
        val generate = GenerateDailyContextUseCase(contexts, sources, LlmProvider { input, _ ->
            payloads += input.messages.single { it.role.wireValue == "user" }.content
            val title = if (payloads.size == 1) "original" else "replacement"
            LlmResponse(COMPLETE_JSON.replace("当天回顾", title), "fake", "local")
        }, settings)

        val queue = mutableListOf<DailyContextRequest>()
        val request = RequestDailyContextUseCase(
            contexts,
            sources,
            settings,
            DailyContextScheduler { queue.add(it) },
        )
        assertEquals(DailyContextRequestResult.QUEUED, request(day, zone, selection("A")))
        generate(queue.removeAt(0))
        assertTrue(payloads.single().contains(a.text))
        assertEquals("original", contexts.find(day)?.content?.title)
        assertEquals(DailyContextRequestResult.QUEUED, request(day, zone, selection("A")))

        sources.sources = listOf(a, b)
        val failure = runCatching { generate(queue.removeAt(0)) }.exceptionOrNull()
        assertTrue(failure is DailyContextGenerationException)

        assertEquals(1, payloads.size)
        assertEquals(listOf("A"), contexts.savedSources.map { it.recordId })
        assertEquals("original", contexts.find(day)?.content?.title)
        assertEquals(DailyContextStatus.FAILED, contexts.find(day)?.status)
        assertEquals(DailyContextFailureCode.SOURCES_CHANGED, contexts.find(day)?.failureCode)

        val retry = request(day, zone, selection("A", "B")) as ConfirmationRequired
        assertTrue(queue.isEmpty())
        assertEquals(2, retry.sourceCount)
        assertEquals(DailyContextRequestResult.QUEUED, request(day, zone, retry.scope))
        generate(queue.single())
        assertEquals(2, payloads.size)
        assertTrue(payloads.last().contains(b.text))
        assertEquals("replacement", contexts.find(day)?.content?.title)
    }

    @Test
    fun `first submission never silently adds or substitutes a recording after the tap`() = runTest {
        for (actual in listOf(listOf(source(), source("extra")), listOf(source("replacement")))) {
            val delivery = Delivery()
            val shown = delivery.visible()
            delivery.sources.sources = actual
            val result = delivery.request(DAY, ZONE, shown)
            assertTrue(result is ConfirmationRequired)
            assertEquals(actual.size, (result as ConfirmationRequired).sourceCount)
            assertTrue(delivery.queue.isEmpty())
            assertNull(delivery.contexts.value)
            delivery.generate(delivery.enqueue(result.scope))
            assertEquals(actual.map { it.recordId }.toSet(), delivery.contexts.savedSources.map { it.recordId }.toSet())
            assertEquals(1, delivery.sent.size)
        }
    }

    @Test
    fun `a new endpoint or model before the initial enqueue requires approval`() = runTest {
        val delivery = Delivery()
        delivery.settings.save("custom", "test", "https://first.example/v1", "model-one")
        val shown = delivery.visible()
        delivery.settings.save("custom", "test", "https://second.example/v1", "model-two")
        val result = delivery.request(DAY, ZONE, shown)
        assertTrue(result is ConfirmationRequired)
        assertEquals("https://second.example/v1", (result as ConfirmationRequired).baseUrl)
        assertEquals("model-two", result.model)
        assertTrue(delivery.queue.isEmpty())
        assertNull(delivery.contexts.value)
    }

    @Test
    fun `an edit replacement or deletion during the first generation sends nothing`() = runTest {
        val original = source()
        for (changed in listOf(
            listOf(original.copy(text = "修改")),
            listOf(original.copy(transcriptId = "replacement")),
            listOf(original.copy(recordedAtMillis = original.recordedAtMillis + 1)),
            emptyList(),
        )) {
            val delivery = Delivery()
            val queued = delivery.enqueue()
            delivery.sources.sources = changed

            delivery.assertStopped(queued, DailyContextFailureCode.SOURCES_CHANGED)
            if (changed.isEmpty()) {
                assertEquals(DailyContextRequestResult.NO_TRANSCRIPTS, delivery.request(DAY, ZONE, delivery.visible()))
            } else {
                assertTrue(delivery.request(DAY, ZONE, delivery.visible()) is ConfirmationRequired)
            }
            assertTrue(delivery.queue.isEmpty())
        }
    }

    @Test
    fun `changing the endpoint model or provider id stops the task until reconfirmed`() = runTest {
        val endpoint = "https://api.deepseek.com"
        val model = "deepseek-v4-flash"
        for (changed in listOf(
            LlmSettings("custom", true, "https://other.example/v1", model),
            LlmSettings("custom", true, endpoint, "replacement-model"),
            LlmSettings("deepseek", true),
        )) {
            val delivery = Delivery()
            delivery.settings.save("custom", "first-key", endpoint, model)
            val queued = delivery.enqueue()
            delivery.settings.save(changed.providerId, "second-key", changed.baseUrl, changed.model)

            delivery.assertStopped(queued, DailyContextFailureCode.PROVIDER_CHANGED)
            val confirmation = delivery.request(DAY, ZONE, delivery.visible()) as ConfirmationRequired
            assertTrue(delivery.queue.isEmpty())
            delivery.generate(delivery.enqueue(confirmation.scope))

            val connection = delivery.sent.single().second
            assertEquals(changed.providerId, connection.preset.id)
            assertEquals(changed.baseUrl.ifEmpty { endpoint }, connection.configuration.baseUrl)
            assertEquals(changed.model.ifEmpty { model }, connection.configuration.model)
            assertEquals("second-key", connection.apiKey)
        }
    }

    @Test
    fun `the checked source list and connection also supply the outgoing request`() = runTest {
        val delivery = Delivery()
        val a = source("A").copy(text = "alpha")
        val b = source("B").copy(text = "beta")
        delivery.sources.sources = listOf(b, a)
        delivery.settings.save("custom", "old-key", "https://MODEL.example:443/v1/chat/completions", " lm ")
        val queued = delivery.enqueue()
        delivery.sources.sources = listOf(a, b)
        delivery.settings.save("custom", "rotated-key", "https://model.example/v1", "lm")
        delivery.settings.onRead = {
            delivery.sources.sources = listOf(source("C").copy(text = "changed"))
            delivery.settings.save("custom", "another-key", "https://other.example", "other")
        }

        delivery.generate(queued)

        val (payload, connection) = delivery.sent.single()
        assertTrue(payload.contains("alpha"))
        assertTrue(payload.indexOf("alpha") < payload.indexOf("beta"))
        assertTrue(!payload.contains("changed"))
        assertEquals(listOf("A", "B"), delivery.contexts.savedSources.map { it.recordId })
        assertEquals("https://model.example/v1", connection.configuration.baseUrl)
        assertEquals("lm", connection.configuration.model)
        assertEquals("rotated-key", connection.apiKey)
    }

    @Test
    fun `confirmation expires when source or provider changes while the dialog is open`() = runTest {
        val delivery = Delivery()
        delivery.generate(delivery.enqueue())
        delivery.sources.sources = listOf(source("new-record"))
        val first = delivery.request(DAY, ZONE, delivery.visible()) as ConfirmationRequired
        delivery.sources.sources = listOf(source())
        val second = delivery.request(DAY, ZONE, first.scope) as ConfirmationRequired
        assertTrue(second.changedAgain)
        delivery.settings.save("custom", "new-key", "https://different.example", "new-model")
        val third = delivery.request(DAY, ZONE, second.scope) as ConfirmationRequired
        assertTrue(third.changedAgain)
        assertEquals("https://different.example", third.baseUrl)
        assertEquals("new-model", third.model)
        assertTrue(delivery.queue.isEmpty())
        assertEquals(DailyContextStatus.SUCCEEDED, delivery.contexts.value?.status)
        assertEquals(third.scope, delivery.enqueue(third.scope).scope)
    }

    @Test
    fun `old tasks and tasks with an incomplete scope need a new confirmation`() = runTest {
        for ((input, provider) in listOf("" to "", "input" to "", "" to "provider")) {
            val delivery = Delivery()
            val request = delivery.enqueue()
            val scope = request.scope.copy(inputFingerprint = input, providerFingerprint = provider)
            delivery.assertStopped(request.copy(scope = scope), DailyContextFailureCode.UNCONFIRMED)
            assertTrue(delivery.request(DAY, ZONE, delivery.visible()) is ConfirmationRequired)
            assertTrue(delivery.queue.isEmpty())
        }
    }

    @Test
    fun `cancellation after persisting queued status but before scheduling releases the day`() = runTest {
        val delivery = Delivery()
        val queued = CompletableDeferred<Unit>()
        delivery.contexts.onQueued = {
            queued.complete(Unit)
            awaitCancellation()
        }
        val running = launch { delivery.request(DAY, ZONE, delivery.visible()) }
        queued.await()
        running.cancel()
        running.join()

        assertTrue(running.isCancelled)
        assertTrue(delivery.queue.isEmpty())
        assertEquals(DailyContextStatus.FAILED, delivery.contexts.value?.status)
        assertEquals(DailyContextFailureCode.CANCELLED, delivery.contexts.value?.failureCode)
        delivery.contexts.onQueued = {}
        delivery.enqueue()
    }

    @Test
    fun `cancellation during either preflight read releases the queued day without sending`() = runTest {
        for (readingSources in listOf(true, false)) {
            val delivery = Delivery()
            val queued = delivery.enqueue()
            val reading = CompletableDeferred<Unit>()
            val suspendRead: suspend () -> Unit = {
                reading.complete(Unit)
                awaitCancellation()
            }
            if (readingSources) delivery.sources.onRead = suspendRead else delivery.settings.onRead = suspendRead

            val running = launch { delivery.generate(queued) }
            reading.await()
            running.cancel()
            running.join()

            assertTrue(running.isCancelled)
            assertEquals(DailyContextStatus.FAILED, delivery.contexts.value?.status)
            assertEquals(DailyContextFailureCode.CANCELLED, delivery.contexts.value?.failureCode)
            assertTrue(delivery.sent.isEmpty())
        }
    }

    @Test
    fun `preflight failures and revoked keys leave the day retryable`() = runTest {
        for (step in listOf("sources", "settings", "key")) {
            val delivery = Delivery()
            val queued = delivery.enqueue()
            when (step) {
                "sources" -> delivery.sources.onRead = { error("read failed") }
                "settings" -> delivery.settings.onRead = { error("read failed") }
                "key" -> delivery.settings.clearApiKey("deepseek")
            }

            delivery.assertStopped(
                queued,
                if (step == "key") DailyContextFailureCode.MISSING_API_KEY else DailyContextFailureCode.PROVIDER_ERROR,
            )
            delivery.sources.onRead = {}
            delivery.settings.onRead = {}
            delivery.settings.save("deepseek", "new-key")
            delivery.generate(delivery.enqueue())
            assertEquals(1, delivery.sent.size)
        }
    }

    @Test
    fun `a committed worker replay cannot send again or consume a newer identical refresh`() = runTest {
        val delivery = Delivery()
        val first = delivery.enqueue()
        delivery.generate(first)
        delivery.generate(first)
        assertEquals(1, delivery.sent.size)

        val refresh = delivery.enqueue()
        delivery.generate(first)
        assertEquals(DailyContextStatus.QUEUED, delivery.contexts.value?.status)
        delivery.generate(refresh)
        delivery.generate(refresh)
        assertEquals(2, delivery.sent.size)
        assertEquals(DailyContextStatus.SUCCEEDED, delivery.contexts.value?.status)
    }

    @Test
    fun `losing the save acknowledgement cannot fail a committed review or send it twice`() = runTest {
        for (cause in listOf(CancellationException("cancelled"), IllegalStateException("interrupted"))) {
            val delivery = Delivery()
            val queued = delivery.enqueue()
            delivery.contexts.afterSave = { throw cause }
            assertEquals(cause, runCatching { delivery.generate(queued) }.exceptionOrNull())
            assertEquals(DailyContextStatus.SUCCEEDED, delivery.contexts.value?.status)
            delivery.generate(queued)
            assertEquals(1, delivery.sent.size)
        }
    }

    @Test
    fun `two requests that start before either enqueues compete for the same day`() = runTest {
        val delivery = Delivery()
        val bothReading = CompletableDeferred<Unit>()
        var reads = 0
        delivery.sources.onRead = {
            if (++reads == 2) bothReading.complete(Unit)
            bothReading.await()
        }
        val requests = List(2) { async { delivery.request(DAY, ZONE, delivery.visible()) } }

        assertEquals(
            setOf(DailyContextRequestResult.QUEUED, DailyContextRequestResult.ALREADY_RUNNING),
            requests.map { it.await() }.toSet(),
        )
        assertEquals(1, delivery.queue.size)
    }

    private suspend fun FakeDailyContextRepository.queue(
        scope: DailyContextScope = scope(),
    ) = DailyContextRequest(scope).also { check(markQueued(it, 0L)) }

    private class Delivery {
        val contexts = FakeDailyContextRepository()
        val sources = FakeSourceRepository(listOf(source()))
        val settings = FakeSettingsRepository(hasKey = true)
        val sent = mutableListOf<Pair<String, LlmConnection>>()
        val queue = mutableListOf<DailyContextRequest>()
        val request = RequestDailyContextUseCase(contexts, sources, settings, DailyContextScheduler { queue.add(it) })
        val generate = GenerateDailyContextUseCase(
            contexts, sources,
            LlmProvider { request, connection ->
                sent += request.messages.last().content to connection
                LlmResponse(COMPLETE_JSON, connection.preset.id, connection.configuration.model)
            },
            settings,
        )

        suspend fun visible() =
            DailyContextSelection(sources.sources.mapTo(mutableSetOf()) { it.recordId }, settings.current())

        suspend fun enqueue(confirmation: DailyContextScope? = null): DailyContextRequest {
            assertEquals(DailyContextRequestResult.QUEUED, request(DAY, ZONE, confirmation ?: visible()))
            return queue.removeAt(0)
        }

        suspend fun assertStopped(request: DailyContextRequest, code: DailyContextFailureCode) {
            assertTrue(runCatching { generate(request) }.isFailure)
            assertEquals(DailyContextStatus.FAILED, contexts.value?.status)
            assertEquals(code, contexts.value?.failureCode)
            assertTrue(sent.isEmpty())
        }
    }

    private companion object {
        const val DAY = "2026-08-27"
        const val ZONE = "Asia/Hong_Kong"

        fun selection(vararg ids: String) = DailyContextSelection(
            ids.toSet().ifEmpty { setOf("record_1") },
            LlmSettings(hasApiKey = true),
        )

        fun scope(sources: List<DailyContextSource> = listOf(source())) = DailyContextScope(
            dayKey = "2026-08-27",
            zoneId = "Asia/Hong_Kong",
            inputFingerprint = dailyContextInputFingerprint(sources),
            providerFingerprint = LlmConnection(LlmSettings(hasApiKey = true), "test-key").providerFingerprint(),
        )

        const val COMPLETE_JSON =
            """{"title":"当天回顾","summary":"完成测试","topics":[],"ideas":[],"questions":[],"decisions":[],"todos":[]}"""

        fun source(recordId: String = "record_1", time: Long = 1_787_760_000_000L) =
            DailyContextSource(recordId, "transcript_$recordId", time, "正文")

        fun dailyContext(content: DailyContextContent) = DailyContext(
            dayKey = "2026-08-27",
            zoneId = "Asia/Hong_Kong",
            content = content,
            structuredJson = COMPLETE_JSON,
            providerId = "deepseek",
            model = "deepseek-v4-flash",
            status = DailyContextStatus.SUCCEEDED,
            inputFingerprint = "old",
            sourceCount = 1,
            generatedAtMillis = 1L,
            updatedAtMillis = 1L,
        )
    }
}

private class FakeDailyContextRepository(
    initial: DailyContext? = null,
    private val markFailedError: Throwable? = null,
) : DailyContextRepository {
    private val state = MutableStateFlow(initial?.let(::listOf).orEmpty())
    var value: DailyContext?
        get() = state.value.singleOrNull()
        private set(value) {
            state.value = value?.let(::listOf).orEmpty()
        }
    var savedSources: List<DailyContextSource> = emptyList()
    var onQueued: suspend () -> Unit = {}
    var afterSave: suspend () -> Unit = {}
    private var requestId: UUID? = null

    override suspend fun find(dayKey: String): DailyContext? = value?.takeIf { it.dayKey == dayKey }

    override suspend fun findPrevious(dayKey: String): DailyContextRevision? = null

    override suspend fun markQueued(request: DailyContextRequest, updatedAtMillis: Long): Boolean {
        if (requestId != null) return false
        requestId = request.id
        value = placeholder(request.scope.dayKey, request.scope.zoneId, DailyContextStatus.QUEUED, updatedAtMillis)
        onQueued()
        return true
    }

    override suspend fun markProcessing(request: DailyContextRequest, updatedAtMillis: Long): Boolean {
        if (request.id != requestId) return false
        value = checkNotNull(value).copy(status = DailyContextStatus.PROCESSING, updatedAtMillis = updatedAtMillis)
        return true
    }

    override suspend fun saveSuccessful(
        request: DailyContextRequest,
        context: DailyContext,
        sources: List<DailyContextSource>,
    ) {
        if (request.id != requestId) return
        requestId = null
        value = context
        savedSources = sources
        afterSave()
    }

    override suspend fun markFailed(
        request: DailyContextRequest,
        failureCode: DailyContextFailureCode,
        updatedAtMillis: Long,
    ) {
        currentCoroutineContext().ensureActive()
        markFailedError?.let { throw it }
        if (request.id != requestId) return
        requestId = null
        value = checkNotNull(value).copy(
            status = DailyContextStatus.FAILED,
            updatedAtMillis = updatedAtMillis,
            failureCode = failureCode,
        )
    }

    private fun placeholder(
        dayKey: String,
        zoneId: String,
        status: DailyContextStatus,
        updatedAtMillis: Long,
    ): DailyContext = value?.copy(
        status = status,
        updatedAtMillis = updatedAtMillis,
        failureCode = null,
    ) ?: DailyContext(
        dayKey = dayKey,
        zoneId = zoneId,
        content = null,
        structuredJson = null,
        providerId = null,
        model = null,
        status = status,
        inputFingerprint = null,
        sourceCount = 0,
        generatedAtMillis = null,
        updatedAtMillis = updatedAtMillis,
    )
}

private class FakeSourceRepository(
    var sources: List<DailyContextSource>,
) : DailyContextSourceRepository {
    var onRead: suspend () -> Unit = {}

    override suspend fun findBetween(
        startMillis: Long,
        endExclusiveMillis: Long,
    ): List<DailyContextSource> {
        onRead()
        return sources
    }
}

private class FakeSettingsRepository(
    hasKey: Boolean,
) : LlmSettingsRepository {
    private val state = MutableStateFlow(LlmSettings(hasApiKey = hasKey))
    private var key = if (hasKey) "test-key" else null
    override val settings: Flow<LlmSettings> = state

    override suspend fun current(): LlmSettings = state.value

    var onRead: suspend () -> Unit = {}

    override suspend fun connection(): LlmConnection = LlmConnection(state.value, key).also { onRead() }

    override suspend fun save(providerId: String, apiKey: String?, baseUrl: String, model: String) {
        key = apiKey ?: key
        state.value = LlmSettings(providerId, key != null, baseUrl, model)
    }

    override suspend fun apiKey(providerId: String): String? = key

    override suspend fun clearApiKey(providerId: String) {
        key = null
        state.value = LlmSettings(providerId, hasApiKey = false)
    }
}
