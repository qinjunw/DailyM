package com.percontext.app.domain.dailycontext

import com.percontext.app.domain.llm.LlmConfigurationException
import com.percontext.app.domain.llm.LlmProvider
import com.percontext.app.domain.llm.LlmSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class GenerateDailyContextUseCase(
    private val contextRepository: DailyContextRepository,
    private val sourceRepository: DailyContextSourceRepository,
    private val llmProvider: LlmProvider,
    private val settingsRepository: LlmSettingsRepository,
    private val payloadBuilder: DailyContextPayloadBuilder = DailyContextPayloadBuilder(),
    private val responseParser: DailyContextResponseParser = DailyContextResponseParser(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend operator fun invoke(request: DailyContextRequest) {
        val (dayKey, zoneId, fingerprint, providerFingerprint) = request.scope
        try {
            if (!contextRepository.markProcessing(request, clock())) return
            if (fingerprint.isBlank() || providerFingerprint.isBlank()) {
                throw DailyContextGenerationException(DailyContextFailureCode.UNCONFIRMED)
            }
            val sources = sourceRepository.orderedSources(dayKey, zoneId)
            if (sources.isEmpty() || dailyContextInputFingerprint(sources) != fingerprint) {
                throw DailyContextGenerationException(DailyContextFailureCode.SOURCES_CHANGED)
            }
            val connection = settingsRepository.connection()
            if (connection.providerFingerprint() != providerFingerprint) {
                throw DailyContextGenerationException(DailyContextFailureCode.PROVIDER_CHANGED)
            }
            if (connection.apiKey == null) throw LlmConfigurationException("Missing API key")

            val payload = payloadBuilder.build(dayKey, zoneId, sources)
            currentCoroutineContext().ensureActive()
            val response = llmProvider.generate(payload, connection)
            val parsed = responseParser.parse(response.content)
            val now = clock()
            contextRepository.saveSuccessful(
                request = request,
                context = DailyContext(
                    dayKey = dayKey,
                    zoneId = zoneId,
                    content = parsed.content,
                    structuredJson = parsed.structuredJson,
                    providerId = response.providerId,
                    model = response.model,
                    status = DailyContextStatus.SUCCEEDED,
                    inputFingerprint = fingerprint,
                    sourceCount = sources.size,
                    generatedAtMillis = now,
                    updatedAtMillis = now,
                ),
                sources = sources,
            )
        } catch (cancellation: CancellationException) {
            contextRepository.markCancelled(request, cancellation, clock)
            throw cancellation
        } catch (error: Throwable) {
            contextRepository.markFailed(
                request = request,
                failureCode = when (error) {
                    is DailyContextGenerationException -> error.failureCode
                    is InvalidDailyContextResponseException -> DailyContextFailureCode.INVALID_RESPONSE
                    is LlmConfigurationException -> DailyContextFailureCode.MISSING_API_KEY
                    else -> DailyContextFailureCode.PROVIDER_ERROR
                },
                updatedAtMillis = clock(),
            )
            throw error
        }
    }
}

class DailyContextGenerationException(val failureCode: DailyContextFailureCode) :
    IllegalStateException(failureCode.name)
