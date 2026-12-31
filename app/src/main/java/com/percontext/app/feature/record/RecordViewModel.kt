package com.percontext.app.feature.record

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.percontext.app.core.media.PlaybackController
import com.percontext.app.core.media.PlaybackState
import com.percontext.app.domain.model.TranscriptStatus
import com.percontext.app.domain.model.VoiceRecord
import com.percontext.app.domain.recording.PendingSave
import com.percontext.app.domain.recording.RecordingDeletion
import com.percontext.app.domain.recording.RecordingFeatureGateway
import com.percontext.app.domain.recording.RecordingSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val PAGE_SIZE = 30

data class RecordUiState(
    val records: List<VoiceRecord> = emptyList(),
    val recordingSession: RecordingSession = RecordingSession.Idle,
    val recordingInputLevel: Float = 0f,
    val playback: PlaybackState = PlaybackState(),
    val totalCount: Int = records.size,
    val pendingSaves: List<PendingSave> = emptyList(),
)

class RecordViewModel(
    private val gateway: RecordingFeatureGateway,
    private val playbackController: PlaybackController,
) : ViewModel() {
    private val mutableMessages = MutableSharedFlow<String>(extraBufferCapacity = 1)

    private val limit = MutableStateFlow(PAGE_SIZE)
    val messages: Flow<String> = mutableMessages

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<RecordUiState> = combine(
        limit.flatMapLatest(gateway::recentRecordings),
        gateway.recordingSession,
        gateway.recordingInputLevel,
        playbackController.state,
        gateway.pendingSaves,
    ) { window, session, inputLevel, playback, pendingSaves ->
        RecordUiState(
            records = window.records,
            recordingSession = session,
            recordingInputLevel = inputLevel,
            playback = playback,
            totalCount = window.totalCount,
            pendingSaves = pendingSaves,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = RecordUiState(),
    )

    fun loadMore() {
        val state = uiState.value
        if (state.records.size < state.totalCount) limit.value = state.records.size + PAGE_SIZE
    }

    suspend fun audioSize(record: VoiceRecord): Long? = gateway.audioSize(record)

    suspend fun transcriptText(recordId: String): String? = try {
        gateway.transcriptText(recordId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    fun startRecording() {
        runCatching { gateway.startRecording() }
            .onFailure { mutableMessages.tryEmit("无法启动录音服务") }
    }

    fun stopRecording() {
        runCatching { gateway.stopRecording() }
            .onFailure { mutableMessages.tryEmit("无法停止录音服务") }
    }

    fun retryRecordingSave(recordId: String) {
        viewModelScope.launch {
            val stored = try {
                gateway.retryRecordingSave(recordId)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                false
            }
            mutableMessages.emit(if (stored) "录音已保存" else "保存失败，请检查原文件和存储空间后重试")
        }
    }

    fun microphonePermissionDenied() {
        mutableMessages.tryEmit("需要麦克风权限才能开始记录")
    }

    fun notificationPermissionDenied() {
        mutableMessages.tryEmit("通知权限未开启；录音状态不会显示在通知栏")
    }

    fun recordingStoragePermissionDenied() {
        mutableMessages.tryEmit("需要存储权限才能把录音保存到 Download")
    }

    fun togglePlayback(record: VoiceRecord) {
        playbackController.toggle(record)
    }

    fun seekPlayback(recordId: String, fraction: Float) {
        playbackController.seekTo(recordId, fraction)
    }

    fun requestTranscription(record: VoiceRecord) {
        if (record.transcriptStatus == TranscriptStatus.QUEUED ||
            record.transcriptStatus == TranscriptStatus.PROCESSING ||
            record.transcriptStatus == TranscriptStatus.SUCCEEDED
        ) {
            return
        }
        if (!gateway.isTranscriptionAvailable()) {
            mutableMessages.tryEmit("SenseVoice 本地模型尚未安装或不可用")
            return
        }

        viewModelScope.launch {
            try {
                gateway.requestTranscription(record.id)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                mutableMessages.emit("未能启动本地转写，录音已保留")
            }
        }
    }

    fun delete(record: VoiceRecord) {
        playbackController.stop(record.id)
        viewModelScope.launch {
            try {
                when (gateway.deleteRecording(record.id)) {
                    RecordingDeletion.DELETED -> Unit
                    RecordingDeletion.NOT_FOUND -> mutableMessages.emit("找不到这段录音")
                    RecordingDeletion.AUDIO_UNCONFIRMED ->
                        mutableMessages.emit("已移除本地记录，音频文件可能仍在下载目录中")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableMessages.emit("未能删除这段录音")
            }
        }
    }

    override fun onCleared() {
        playbackController.release()
    }
}
