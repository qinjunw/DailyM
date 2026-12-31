package com.percontext.app.domain.asr

private val spokenCharacter = Regex("[\\p{L}\\p{N}]")

fun hasValidTranscriptText(text: String?): Boolean =
    text != null && spokenCharacter.containsMatchIn(text)

class NoSpeechRecognizedException : IllegalStateException("未识别到有效语音")

fun interface AsrProvider {
    suspend fun transcribe(audioLocation: String, onReady: suspend () -> Unit): TranscriptResult

    suspend fun transcribe(audioLocation: String): TranscriptResult = transcribe(audioLocation) {}
}

data class TranscriptResult(
    val text: String,
    val language: String?,
    val segments: List<TranscriptSegment>,
    val provider: String,
    val model: String,
)

data class TranscriptSegment(
    val startMillis: Long,
    val endMillis: Long,
    val text: String,
)
