package com.percontext.app.data.repository

import com.percontext.app.data.db.DailyContextDao
import com.percontext.app.data.db.DailyContextEntity
import com.percontext.app.data.db.DailyContextRow
import com.percontext.app.data.db.DailyContextSourceDao
import com.percontext.app.data.db.DailyContextSourceEntity
import com.percontext.app.domain.asr.hasValidTranscriptText
import com.percontext.app.domain.dailycontext.DAILY_CONTEXT_SCHEMA_VERSION
import com.percontext.app.domain.dailycontext.DailyContext
import com.percontext.app.domain.dailycontext.DailyContextFailureCode
import com.percontext.app.domain.dailycontext.DailyContextRepository
import com.percontext.app.domain.dailycontext.DailyContextRequest
import com.percontext.app.domain.dailycontext.DailyContextResponseParser
import com.percontext.app.domain.dailycontext.DailyContextRevision
import com.percontext.app.domain.dailycontext.DailyContextSource
import com.percontext.app.domain.dailycontext.DailyContextSourceRepository
import com.percontext.app.domain.dailycontext.DailyContextStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class RoomDailyContextRepository(
    private val dao: DailyContextDao,
    private val parser: DailyContextResponseParser = DailyContextResponseParser(),
) : DailyContextRepository {
    fun observeDays(firstDay: String, endExclusive: String): Flow<List<String>> =
        dao.observeDays(firstDay, endExclusive)

    fun observeDay(dayKey: String): Flow<DailyContext?> = dao.observeDay(dayKey)
        .distinctUntilChanged()
        .map { it?.let(::toDomain) }
        .flowOn(Dispatchers.Default)

    override suspend fun find(dayKey: String): DailyContext? = dao.find(dayKey)?.let(::toDomain)

    override suspend fun findPrevious(dayKey: String): DailyContextRevision? = withContext(Dispatchers.IO) {
        val previous = dao.findPrevious(dayKey) ?: return@withContext null
        DailyContextRevision(
            dayKey = previous.dayKey,
            zoneId = previous.zoneId,
            content = parser.parse(previous.structuredJson).content,
            generatedAtMillis = previous.generatedAtMillis,
            providerId = previous.providerId,
            model = previous.model,
        )
    }

    override suspend fun markQueued(request: DailyContextRequest, updatedAtMillis: Long): Boolean =
        dao.queueIfAvailable(
            DailyContextEntity(
                dayKey = request.scope.dayKey,
                zoneId = request.scope.zoneId,
                title = null,
                summary = null,
                structuredJson = null,
                schemaVersion = DAILY_CONTEXT_SCHEMA_VERSION,
                providerId = null,
                model = null,
                status = DailyContextStatus.QUEUED.name,
                inputFingerprint = request.scope.inputFingerprint,
                generatedAtMillis = null,
                updatedAtMillis = updatedAtMillis,
                failureCode = null,
                requestId = request.id.toString(),
            ),
        )

    suspend fun cancelQueued(dayKey: String, requestId: String): Boolean =
        dao.cancelQueued(dayKey, requestId, System.currentTimeMillis()) == 1

    override suspend fun markProcessing(request: DailyContextRequest, updatedAtMillis: Long): Boolean =
        dao.markProcessing(request.scope.dayKey, request.id.toString(), updatedAtMillis) == 1

    override suspend fun saveSuccessful(
        request: DailyContextRequest,
        context: DailyContext,
        sources: List<DailyContextSource>,
    ) {
        requireNotNull(context.content)
        requireNotNull(context.structuredJson)
        dao.saveWithSources(
            requestId = request.id.toString(),
            context = DailyContextEntity(
                dayKey = context.dayKey,
                zoneId = context.zoneId,
                title = context.content.title,
                summary = context.content.summary,
                structuredJson = context.structuredJson,
                schemaVersion = context.schemaVersion,
                providerId = context.providerId,
                model = context.model,
                status = context.status.name,
                inputFingerprint = context.inputFingerprint,
                generatedAtMillis = context.generatedAtMillis,
                updatedAtMillis = context.updatedAtMillis,
                failureCode = null,
            ),
            sources = sources.map { source ->
                DailyContextSourceEntity(
                    dayKey = context.dayKey,
                    recordId = source.recordId,
                    transcriptId = source.transcriptId,
                    position = source.position,
                    recordedAtMillis = source.recordedAtMillis,
                )
            },
        )
    }

    override suspend fun markFailed(
        request: DailyContextRequest,
        failureCode: DailyContextFailureCode,
        updatedAtMillis: Long,
    ) {
        dao.markFailed(request.scope.dayKey, request.id.toString(), failureCode.name, updatedAtMillis)
    }

    private fun toDomain(row: DailyContextRow): DailyContext {
        val entity = row.context
        val parsed = entity.structuredJson?.let { raw -> runCatching { parser.parse(raw).content }.getOrNull() }
        return DailyContext(
            dayKey = entity.dayKey,
            zoneId = entity.zoneId,
            content = parsed,
            structuredJson = entity.structuredJson,
            schemaVersion = entity.schemaVersion,
            providerId = entity.providerId,
            model = entity.model,
            status = DailyContextStatus.valueOf(entity.status),
            inputFingerprint = entity.inputFingerprint,
            sourceCount = row.sourceCount,
            generatedAtMillis = entity.generatedAtMillis,
            updatedAtMillis = entity.updatedAtMillis,
            failureCode = entity.failureCode?.let(DailyContextFailureCode::valueOf),
            requestId = entity.requestId,
        )
    }
}

class RoomDailyContextSourceRepository(
    private val dao: DailyContextSourceDao,
) : DailyContextSourceRepository {
    override suspend fun findBetween(
        startMillis: Long,
        endExclusiveMillis: Long,
    ): List<DailyContextSource> = dao.findBetween(startMillis, endExclusiveMillis)
        .filter { hasValidTranscriptText(it.text) }
        .map { row ->
            DailyContextSource(
                recordId = row.recordId,
                transcriptId = row.transcriptId,
                recordedAtMillis = row.recordedAtMillis,
                text = row.text,
            )
        }
}
