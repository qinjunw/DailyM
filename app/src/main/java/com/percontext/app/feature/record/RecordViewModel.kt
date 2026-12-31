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
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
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

    private val transcriptionChecks = mutableMapOf<String, Job>()
    private val limit = MutableStateFlow(PAGE_SIZE)
    val messages: Flow<String> = mutableMessages
    val playback: StateFlow<PlaybackState> = playbackController.state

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

    internal fun copyPickerFailed() {
        mutableMessages.tryEmit("无法打开文件选择器，请重试")
    }

    internal fun saveRecordingCopy(recordId: String?, destination: String?) {
        if (destination == null) return
        if (recordId == null) {
            mutableMessages.tryEmit("请重新选择要另存的录音")
            return
        }
        viewModelScope.launch {
            val copied = try {
                gateway.saveRecordingCopy(recordId, destination)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            mutableMessages.emit(
                if (copied) "已另存 M4A 副本，原录音仍待保存"
                else "另存失败，请检查原录音和保存位置后重试",
            )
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

    suspend fun toggleDayPlayback(recordId: String): Boolean = try {
        val record = gateway.findRecording(recordId)
        currentCoroutineContext().ensureActive()
        if (record == null) {
            mutableMessages.emit("找不到这段录音")
            false
        } else {
            playbackController.toggle(record)
            true
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        mutableMessages.emit("无法播放这段录音")
        false
    }

    fun stopPlayback(recordId: String) {
        playbackController.stop(recordId)
    }

    fun seekPlayback(recordId: String, fraction: Float) {
        playbackController.seekTo(recordId, fraction)
    }

    fun requestTranscription(record: VoiceRecord) = requestTranscription(record.id, record.transcriptStatus)

    fun requestTranscription(recordId: String, status: TranscriptStatus) {
        if (status.isActive || status == TranscriptStatus.SUCCEEDED) return

        viewModelScope.launch {
            val check = coroutineContext.job
            if (transcriptionChecks.putIfAbsent(recordId, check) != null) return@launch
            try {
                val available = try {
                    gateway.isTranscriptionAvailable()
                } finally {
                    transcriptionChecks.remove(recordId, check)
                }
                ensureActive()
                if (!available) {
                    mutableMessages.emit("SenseVoice 本地模型尚未安装或不可用")
                } else {
                    gateway.requestTranscription(recordId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableMessages.emit("未能启动本地转写，请稍后重试")
            }
        }
    }

    fun cancelTranscription(recordId: String) {
        viewModelScope.launch {
            try {
                val check = transcriptionChecks.remove(recordId)
                check?.cancel()
                if (!gateway.cancelTranscription(recordId) && check == null) {
                    mutableMessages.emit("转写任务已结束或已取消")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableMessages.emit("未能取消转写，请稍后重试")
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
