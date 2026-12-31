package com.percontext.app.domain.dailycontext

import com.percontext.app.domain.llm.LlmSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class RequestDailyContextUseCase(
    private val contextRepository: DailyContextRepository,
    private val sourceRepository: DailyContextSourceRepository,
    private val settingsRepository: LlmSettingsRepository,
    private val scheduler: DailyContextScheduler,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend operator fun invoke(
        dayKey: String,
        zoneId: String,
        confirmedScope: DailyContextScope? = null,
    ): DailyContextRequestResult {
        val current = contextRepository.find(dayKey)
        if (current?.status == DailyContextStatus.QUEUED ||
            current?.status == DailyContextStatus.PROCESSING
        ) {
            return DailyContextRequestResult.ALREADY_RUNNING
        }

        val sources = sourceRepository.orderedSources(dayKey, zoneId)
        if (sources.isEmpty()) return DailyContextRequestResult.NO_TRANSCRIPTS

        val connection = settingsRepository.connection()
        if (connection.apiKey == null) return DailyContextRequestResult.MISSING_API_KEY

        val scope = DailyContextScope(
            dayKey = dayKey,
            zoneId = zoneId,
            inputFingerprint = dailyContextInputFingerprint(sources),
            providerFingerprint = connection.providerFingerprint(),
        )
        val inputChanged = current?.content != null &&
            (current.inputFingerprint != scope.inputFingerprint || current.zoneId != zoneId)
        if (confirmedScope != scope &&
            (confirmedScope != null || inputChanged || current?.failureCode?.requiresConfirmation == true)
        ) {
            return DailyContextRequestResult.ConfirmationRequired(
                scope = scope,
                sourceCount = sources.size,
                providerName = connection.preset.displayName,
                baseUrl = connection.configuration.baseUrl,
                model = connection.configuration.model,
                changedAgain = confirmedScope != null,
            )
        }

        val request = DailyContextRequest(scope)
        return try {
            if (!contextRepository.markQueued(request, clock())) return DailyContextRequestResult.ALREADY_RUNNING
            scheduler.enqueue(request)
            DailyContextRequestResult.QUEUED
        } catch (cancellation: CancellationException) {
            contextRepository.markCancelled(request, cancellation, clock)
            throw cancellation
        } catch (_: Throwable) {
            withContext(NonCancellable) {
                contextRepository.markFailed(
                    request = request,
                    failureCode = DailyContextFailureCode.ENQUEUE_FAILED,
                    updatedAtMillis = clock(),
                )
            }
            DailyContextRequestResult.ENQUEUE_FAILED
        }
    }
}

sealed interface DailyContextRequestResult {
    data class ConfirmationRequired(
        val scope: DailyContextScope,
        val sourceCount: Int,
        val providerName: String,
        val baseUrl: String,
        val model: String,
        val changedAgain: Boolean,
    ) : DailyContextRequestResult

    data object QUEUED : DailyContextRequestResult
    data object NO_TRANSCRIPTS : DailyContextRequestResult
    data object MISSING_API_KEY : DailyContextRequestResult
    data object ALREADY_RUNNING : DailyContextRequestResult
    data object ENQUEUE_FAILED : DailyContextRequestResult
}
