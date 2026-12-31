package com.percontext.app

import android.app.Application
import android.content.Context
import com.percontext.app.core.media.AndroidPcmAudioDecoder
import com.percontext.app.data.db.PerContextDatabase
import com.percontext.app.data.file.PendingRecordingSaves
import com.percontext.app.data.file.createAudioFileStore
import com.percontext.app.data.file.openRecordingCopy
import com.percontext.app.data.file.pendingRecordingDataStore
import com.percontext.app.data.llm.OpenAiCompatibleLlmProvider
import com.percontext.app.data.llm.createLlmHttpClient
import com.percontext.app.data.provider.SenseVoiceAsrProvider
import com.percontext.app.data.provider.SenseVoiceModelStore
import com.percontext.app.data.repository.RoomDailyContextRepository
import com.percontext.app.data.repository.RoomDailyContextSourceRepository
import com.percontext.app.data.repository.RoomTranscriptRepository
import com.percontext.app.data.repository.RoomVoiceRecordRepository
import com.percontext.app.data.settings.createAppearanceSettingsRepository
import com.percontext.app.data.settings.createLlmSettingsRepository
import com.percontext.app.domain.asr.RequestTranscriptionUseCase
import com.percontext.app.domain.asr.TranscribeRecordUseCase
import com.percontext.app.domain.asr.TranscriptionRequest
import com.percontext.app.domain.dailycontext.DailyContextApproval
import com.percontext.app.domain.dailycontext.DailyContextRequest
import com.percontext.app.domain.dailycontext.GenerateDailyContextUseCase
import com.percontext.app.domain.dailycontext.LocalDateRange
import com.percontext.app.domain.dailycontext.RequestDailyContextUseCase
import com.percontext.app.domain.llm.LlmProviderPresets
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.DeleteRecordingUseCase
import com.percontext.app.domain.recording.RecordingDeletion
import com.percontext.app.domain.recording.RecordingFeatureGateway
import com.percontext.app.domain.repository.TranscriptRepository
import com.percontext.app.feature.review.ReviewFeatureGateway
import com.percontext.app.feature.settings.ProviderSettingsGateway
import com.percontext.app.service.asr.WorkManagerTranscriptionScheduler
import com.percontext.app.service.dailycontext.WorkManagerDailyContextScheduler
import com.percontext.app.service.recording.CompletedRecordingWriter
import com.percontext.app.service.recording.RecordingServiceController
import com.percontext.app.service.recording.RecordingSessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PerContextApplication : Application() {
    private val dependencies = lazy { AppContainer(this) }
    val container: AppContainer by dependencies

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (dependencies.isInitialized()) container.releaseIdleSession()
    }
}

class AppContainer(
    context: Context,
) : RecordingFeatureGateway, ReviewFeatureGateway, ProviderSettingsGateway {
    val recordingSessionStore = RecordingSessionStore()
    val audioFileStore = createAudioFileStore(context)
    private val resolver = context.applicationContext.contentResolver
    override val recordingSession = recordingSessionStore.session
    override val recordingInputLevel = recordingSessionStore.inputLevel

    private val database = PerContextDatabase.create(context)
    val voiceRecordRepository = RoomVoiceRecordRepository(
        recordDao = database.recordDao(),
        audioFileStore = audioFileStore,
    )
    override fun recentRecordings(limit: Int) = voiceRecordRepository.observeRecent(limit)

    override suspend fun findRecording(recordId: String) = voiceRecordRepository.findById(recordId)

    override suspend fun audioSize(record: VoiceRecord) = voiceRecordRepository.audioSize(record)

    override suspend fun transcriptText(recordId: String) = voiceRecordRepository.transcriptText(recordId)

    internal val recordingWriter = CompletedRecordingWriter(
        repository = voiceRecordRepository,
        files = audioFileStore,
        saves = PendingRecordingSaves(context.applicationContext.pendingRecordingDataStore),
    )
    override val pendingSaves = recordingWriter.pendingSaves
    internal val transcriptRepository: TranscriptRepository =
        RoomTranscriptRepository(database.transcriptDao())
    private val senseVoiceModelStore by lazy { SenseVoiceModelStore.create(context) }
    private val localAsr = lazy {
        SenseVoiceAsrProvider(
            audioDecoder = AndroidPcmAudioDecoder(context),
            modelStore = senseVoiceModelStore,
            recordingSession = recordingSessionStore.session,
        )
    }

    internal fun releaseIdleSession() {
        if (localAsr.isInitialized()) localAsr.value.releaseIdleSession()
    }

    private val transcribeRecordUseCase by lazy {
        TranscribeRecordUseCase(
            voiceRecordRepository = voiceRecordRepository,
            transcriptRepository = transcriptRepository,
            asrProvider = localAsr.value,
        )
    }
    private val transcriptionScheduler = WorkManagerTranscriptionScheduler(context)
    private val deleteRecordingUseCase = DeleteRecordingUseCase(
        voiceRecordRepository = voiceRecordRepository,
        transcriptionCanceller = transcriptionScheduler,
    )
    private val requestTranscriptionUseCase = RequestTranscriptionUseCase(
        transcriptRepository = transcriptRepository,
        transcriptionScheduler = transcriptionScheduler,
    )
    private val recordingServiceController = RecordingServiceController(context)
    private val dailyContextRepository = RoomDailyContextRepository(database.dailyContextDao())
    private val dailyContextSourceRepository =
        RoomDailyContextSourceRepository(database.dailyContextSourceDao())
    private val llmSettingsRepository = createLlmSettingsRepository(context)
    val appearanceSettingsRepository = createAppearanceSettingsRepository(context)
    private val dailyContextScheduler = WorkManagerDailyContextScheduler(context)
    private val generateDailyContextUseCase by lazy {
        GenerateDailyContextUseCase(
            contextRepository = dailyContextRepository,
            sourceRepository = dailyContextSourceRepository,
            settingsRepository = llmSettingsRepository,
            llmProvider = OpenAiCompatibleLlmProvider(createLlmHttpClient()),
        )
    }
    private val requestDailyContextUseCase = RequestDailyContextUseCase(
        contextRepository = dailyContextRepository,
        sourceRepository = dailyContextSourceRepository,
        settingsRepository = llmSettingsRepository,
        scheduler = dailyContextScheduler,
    )

    override fun dailyContext(dayKey: String) = dailyContextRepository.observeDay(dayKey)

    override fun contextDays(firstDay: String, endExclusive: String) =
        dailyContextRepository.observeDays(firstDay, endExclusive)

    override fun recordingsByDay(range: LocalDateRange) =
        voiceRecordRepository.recordingsByDay(range)

    override val providerPresets = LlmProviderPresets.all
    override val providerSettings = llmSettingsRepository.settings

    override fun startRecording() {
        recordingServiceController.start()
    }

    override fun stopRecording() {
        recordingServiceController.stop()
    }

    override suspend fun retryRecordingSave(recordId: String): Boolean =
        recordingWriter.retry(recordId)

    override suspend fun saveRecordingCopy(recordId: String, destination: String): Boolean =
        recordingWriter.saveCopy(recordId, destination, resolver::openRecordingCopy)

    override suspend fun isTranscriptionAvailable(): Boolean = withContext(Dispatchers.IO) {
        senseVoiceModelStore.isReady()
    }

    override suspend fun requestTranscription(recordId: String): Boolean =
        requestTranscriptionUseCase(recordId)

    override suspend fun cancelTranscription(recordId: String): Boolean =
        requestTranscriptionUseCase.cancel(recordId)

    override suspend fun deleteRecording(recordId: String): RecordingDeletion =
        recordingWriter.delete(recordId, deleteRecordingUseCase::invoke)

    override suspend fun previousDailyContext(dayKey: String) =
        dailyContextRepository.findPrevious(dayKey)

    override suspend fun cancelWaiting(dayKey: String, requestId: String): Boolean {
        if (!dailyContextRepository.cancelQueued(dayKey, requestId)) return false
        dailyContextScheduler.cancel(requestId)
        return true
    }

    override suspend fun requestDailyContext(
        dayKey: String,
        zoneId: String,
        approval: DailyContextApproval,
    ) = requestDailyContextUseCase(dayKey, zoneId, approval)

    override suspend fun saveProviderSettings(providerId: String, apiKey: String?, baseUrl: String, model: String) =
        llmSettingsRepository.save(providerId, apiKey, baseUrl, model)

    override suspend fun providerApiKey(providerId: String): String? =
        llmSettingsRepository.apiKey(providerId)

    override suspend fun clearProviderApiKey(providerId: String) =
        llmSettingsRepository.clearApiKey(providerId)

    suspend fun transcribeRecord(request: TranscriptionRequest) = transcribeRecordUseCase(request)

    suspend fun generateDailyContext(request: DailyContextRequest) = generateDailyContextUseCase(request)
}
