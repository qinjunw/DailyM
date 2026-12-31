package com.percontext.app.data.provider

import com.percontext.app.domain.asr.NoSpeechRecognizedException
import com.percontext.app.domain.asr.TranscriptResult
import com.percontext.app.domain.asr.hasValidTranscriptText

internal fun TranscriptResult.offsetBy(offsetMillis: Long): TranscriptResult = copy(
    segments = segments.map { segment ->
        segment.copy(
            startMillis = segment.startMillis + offsetMillis,
            endMillis = segment.endMillis + offsetMillis,
        )
    },
)

internal fun mergeTranscriptChunks(chunks: List<TranscriptResult>): TranscriptResult {
    val spoken = chunks.filter { hasValidTranscriptText(it.text) }
    val first = spoken.firstOrNull() ?: throw NoSpeechRecognizedException()
    check(chunks.all { chunk -> chunk.provider == first.provider && chunk.model == first.model }) {
        "Cannot merge transcript chunks from different providers or models"
    }
    return TranscriptResult(
        text = spoken.joinToString(separator = "\n") { it.text.trim() },
        language = spoken.firstNotNullOfOrNull(TranscriptResult::language),
        segments = spoken.flatMap(TranscriptResult::segments),
        provider = first.provider,
        model = first.model,
    )
}
