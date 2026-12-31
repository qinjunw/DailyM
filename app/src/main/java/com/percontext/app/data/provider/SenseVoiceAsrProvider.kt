package com.percontext.app.data.provider

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.percontext.app.core.media.PcmAudioDecoder
import com.percontext.app.core.media.PcmDecodeResult
import com.percontext.app.core.media.PcmWindowChunker
import com.percontext.app.domain.asr.AsrProvider
import com.percontext.app.domain.asr.SingleSessionAsrProvider
import com.percontext.app.domain.asr.TranscriptResult
import com.percontext.app.domain.asr.TranscriptSegment
import com.percontext.app.domain.recording.RecordingSession
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToLong

internal fun interface SenseVoiceRecognizerSessionFactory {
    fun create(modelFiles: SenseVoiceModelFiles): SenseVoiceRecognizerSession
}

internal interface SenseVoiceRecognizerSession : AutoCloseable {
    fun transcribeWindow(samples: FloatArray): TranscriptResult
}

class SenseVoiceAsrProvider internal constructor(
    private val audioDecoder: PcmAudioDecoder,
    requireModelFiles: () -> SenseVoiceModelFiles,
    recordingSession: StateFlow<RecordingSession>,
    private val dispatcher: CoroutineDispatcher,
    sessionFactory: SenseVoiceRecognizerSessionFactory,
    private val windowSampleCount: Int,
) : AsrProvider {
    constructor(
        audioDecoder: PcmAudioDecoder,
        modelStore: SenseVoiceModelStore,
        recordingSession: StateFlow<RecordingSession>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : this(
        audioDecoder = audioDecoder,
        requireModelFiles = modelStore::requireReady,
        recordingSession = recordingSession,
        dispatcher = dispatcher,
        sessionFactory = NativeSenseVoiceRecognizerSessionFactory,
        windowSampleCount = DEFAULT_WINDOW_SAMPLE_COUNT,
    )

    private val sessions = SingleSessionAsrProvider(
        recordingSession = recordingSession,
        openSession = { sessionFactory.create(requireModelFiles()) },
        idleScope = CoroutineScope(SupervisorJob() + dispatcher),
        recognize = ::recognize,
    )

    fun releaseIdleSession() = sessions.releaseIdleSession()

    override suspend fun transcribe(
        audioLocation: String,
        onReady: suspend () -> Unit,
    ): TranscriptResult = withContext(dispatcher) {
        sessions.transcribe(audioLocation, onReady)
    }

    private suspend fun recognize(
        audioLocation: String,
        acquireSession: suspend () -> SenseVoiceRecognizerSession,
    ): TranscriptResult {
        val transcriptionContext = currentCoroutineContext()
        val transcriptChunks = mutableListOf<TranscriptResult>()
        val chunker = PcmWindowChunker(windowSampleCount) { window ->
            transcriptionContext.ensureActive()
            if (window.samples.none { abs(it) > SILENCE_PEAK }) return@PcmWindowChunker
            val offsetMillis = window.startSampleIndex * 1_000L /
                PcmDecodeResult.TARGET_SAMPLE_RATE
            val result = acquireSession().transcribeWindow(window.samples)
            transcriptionContext.ensureActive()
            transcriptChunks += result.offsetBy(offsetMillis)
        }
        audioDecoder.decodeMono16Khz(audioLocation) { samples ->
            transcriptionContext.ensureActive()
            chunker.accept(samples)
        }
        transcriptionContext.ensureActive()
        chunker.finish()
        return mergeTranscriptChunks(transcriptChunks)
    }

    private companion object {
        const val SILENCE_PEAK = 16f / 32_768f
        const val WINDOW_DURATION_SECONDS = 30
        const val DEFAULT_WINDOW_SAMPLE_COUNT =
            PcmDecodeResult.TARGET_SAMPLE_RATE * WINDOW_DURATION_SECONDS
    }
}

private object NativeSenseVoiceRecognizerSessionFactory : SenseVoiceRecognizerSessionFactory {
    override fun create(modelFiles: SenseVoiceModelFiles): SenseVoiceRecognizerSession =
        NativeSenseVoiceRecognizerSession(modelFiles)
}

private class NativeSenseVoiceRecognizerSession(
    modelFiles: SenseVoiceModelFiles,
) : SenseVoiceRecognizerSession {
    private val recognizer = createRecognizer(modelFiles)

    override fun transcribeWindow(samples: FloatArray): TranscriptResult {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, PcmDecodeResult.TARGET_SAMPLE_RATE)
            recognizer.decode(stream)
            return recognizer.getResult(stream).toDomainResult()
        } finally {
            stream.release()
        }
    }

    override fun close() {
        recognizer.release()
    }
}

private fun createRecognizer(modelFiles: SenseVoiceModelFiles): OfflineRecognizer =
    OfflineRecognizer(
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(
                sampleRate = PcmDecodeResult.TARGET_SAMPLE_RATE,
                featureDim = 80,
                dither = 0f,
            ),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = modelFiles.model.absolutePath,
                    language = "zh",
                    useInverseTextNormalization = true,
                ),
                tokens = modelFiles.tokens.absolutePath,
                numThreads = THREAD_COUNT,
                provider = "cpu",
            ),
        ),
    )

private fun OfflineRecognizerResult.toDomainResult(): TranscriptResult = TranscriptResult(
    text = text,
    language = lang.takeIf(String::isNotBlank),
    segments = tokens.mapIndexedNotNull { index, token ->
        val startSeconds = timestamps.getOrNull(index) ?: return@mapIndexedNotNull null
        val endSeconds = durations.getOrNull(index)
            ?.let(startSeconds::plus)
            ?: timestamps.getOrNull(index + 1)
            ?: startSeconds
        TranscriptSegment(
            startMillis = (startSeconds * 1_000f).roundToLong(),
            endMillis = (endSeconds * 1_000f).roundToLong(),
            text = token,
        )
    },
    provider = PROVIDER_ID,
    model = MODEL_ID,
)

private const val THREAD_COUNT = 4
private const val PROVIDER_ID = "sherpa-onnx"
private const val MODEL_ID = "sensevoice-int8-2024-07-17"
