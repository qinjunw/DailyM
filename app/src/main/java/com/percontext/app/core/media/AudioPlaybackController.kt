package com.percontext.app.core.media

import android.content.Context
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.percontext.app.domain.model.VoiceRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class PlaybackState(
    val recordId: String? = null,
    val isPlaying: Boolean = false,
    val positionMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val error: String? = null,
)

interface PlaybackController {
    val state: StateFlow<PlaybackState>

    fun toggle(record: VoiceRecord)

    fun seekTo(recordId: String, fraction: Float)

    fun stop(recordId: String)

    fun release()
}

class AudioPlaybackController internal constructor(createPlayer: () -> Player) : PlaybackController {
    constructor(context: Context) : this({ ExoPlayer.Builder(context.applicationContext).build() })

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val playerHandle = lazy { createPlayer().also(::observePlayer) }
    private val player: Player by playerHandle
    private val mutableState = MutableStateFlow(PlaybackState())
    private var progressJob: Job? = null
    private var selectedDurationMillis: Long = 0L

    override val state: StateFlow<PlaybackState> = mutableState.asStateFlow()

    private fun observePlayer(player: Player) {
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updateState()
                    if (isPlaying) startProgressUpdates() else progressJob?.cancel()
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    updateState()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    updateState()
                }

                override fun onPlayerError(error: PlaybackException) {
                    mutableState.value = mutableState.value.copy(
                        isPlaying = false,
                        error = "无法播放这段录音",
                    )
                }
            },
        )
    }

    override fun toggle(record: VoiceRecord) {
        if (!scope.isActive) return
        val current = mutableState.value
        if (current.recordId != record.id || current.error != null) {
            selectedDurationMillis = record.durationMillis
            mutableState.value = PlaybackState(
                recordId = record.id,
                durationMillis = record.durationMillis,
            )
            player.setMediaItem(MediaItem.fromUri(record.audioLocation.toUri()))
            player.prepare()
            player.play()
            return
        }

        if (playbackRequested) {
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
            player.play()
        }
    }

    override fun seekTo(recordId: String, fraction: Float) {
        if (mutableState.value.recordId != recordId) return
        val duration = resolvedDuration()
        if (duration <= 0L) return

        player.seekTo((duration * fraction.coerceIn(0f, 1f)).toLong())
        updateState()
    }

    override fun stop(recordId: String) {
        if (mutableState.value.recordId != recordId) return
        player.stop()
        player.clearMediaItems()
        mutableState.value = PlaybackState()
    }

    override fun release() {
        progressJob?.cancel()
        if (playerHandle.isInitialized()) player.release()
        scope.cancel()
    }

    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                updateState()
                delay(250L)
            }
        }
    }

    private val playbackRequested: Boolean
        get() = player.playWhenReady &&
            (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY)

    private fun updateState() {
        val current = mutableState.value
        if (current.recordId == null) return
        mutableState.value = current.copy(
            isPlaying = playbackRequested && current.error == null,
            positionMillis = player.currentPosition.coerceAtLeast(0L),
            durationMillis = resolvedDuration(),
        )
    }

    private fun resolvedDuration(): Long = player.duration
        .takeIf { it > 0L }
        ?: selectedDurationMillis
}
