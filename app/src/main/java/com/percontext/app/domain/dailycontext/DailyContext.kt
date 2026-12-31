package com.percontext.app.domain.dailycontext

import com.percontext.app.domain.llm.LlmSettings
import java.util.UUID

data class DailyContext(
    val dayKey: String,
    val zoneId: String,
    val content: DailyContextContent?,
    val structuredJson: String?,
    val schemaVersion: String = DAILY_CONTEXT_SCHEMA_VERSION,
    val providerId: String?,
    val model: String?,
    val status: DailyContextStatus,
    val inputFingerprint: String?,
    val sourceCount: Int,
    val generatedAtMillis: Long?,
    val updatedAtMillis: Long,
    val failureCode: DailyContextFailureCode? = null,
    val requestId: String? = null,
)

data class DailyContextRevision(
    val dayKey: String,
    val zoneId: String,
    val content: DailyContextContent,
    val generatedAtMillis: Long?,
    val providerId: String?,
    val model: String?,
)

fun DailyContext.revision(): DailyContextRevision? = content?.let {
    DailyContextRevision(dayKey, zoneId, it, generatedAtMillis, providerId, model)
}

data class DailyContextContent(
    val title: String,
    val summary: String,
    val topics: List<String>,
    val ideas: List<String>,
    val questions: List<String>,
    val decisions: List<String>,
    val todos: List<String>,
)

data class DailyContextSource(
    val recordId: String,
    val transcriptId: String,
    val recordedAtMillis: Long,
    val text: String,
    val position: Int = 0,
)

enum class DailyContextStatus {
    QUEUED,
    PROCESSING,
    SUCCEEDED,
    FAILED;

    val isActive: Boolean get() = this == QUEUED || this == PROCESSING
}

sealed interface DailyContextApproval

data class DailyContextSelection(
    val recordIds: Set<String>,
    val settings: LlmSettings,
) : DailyContextApproval

data class DailyContextScope(
    val dayKey: String,
    val zoneId: String,
    val inputFingerprint: String,
    val providerFingerprint: String,
) : DailyContextApproval

data class DailyContextRequest(
    val scope: DailyContextScope,
    val id: UUID = UUID.randomUUID(),
)

enum class DailyContextFailureCode(val requiresConfirmation: Boolean = false) {
    SOURCES_CHANGED(true),
    PROVIDER_CHANGED(true),
    UNCONFIRMED(true),
    NO_TRANSCRIPTS,
    MISSING_API_KEY,
    PROVIDER_ERROR,
    INVALID_RESPONSE,
    ENQUEUE_FAILED,
    CANCELLED,
}

const val DAILY_CONTEXT_SCHEMA_VERSION = "daily_context.v1"
