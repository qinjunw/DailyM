package com.percontext.app.domain.recording

import com.percontext.app.domain.model.RecordingWindow
import com.percontext.app.domain.model.VoiceRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface RecordingFeatureGateway {
    val pendingSaves: Flow<List<PendingSave>>
    val recordingSession: StateFlow<RecordingSession>
    val recordingInputLevel: StateFlow<Float>

    fun recentRecordings(limit: Int): Flow<RecordingWindow>

    suspend fun findRecording(recordId: String): VoiceRecord?

    suspend fun audioSize(record: VoiceRecord): Long?

    suspend fun transcriptText(recordId: String): String?

    fun startRecording()

    fun stopRecording()

    suspend fun retryRecordingSave(recordId: String): Boolean

    suspend fun saveRecordingCopy(recordId: String, destination: String): Boolean

    suspend fun isTranscriptionAvailable(): Boolean

    suspend fun requestTranscription(recordId: String): Boolean

    suspend fun cancelTranscription(recordId: String): Boolean

    suspend fun deleteRecording(recordId: String): RecordingDeletion
}
