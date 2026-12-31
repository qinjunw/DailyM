package com.percontext.app.service.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.percontext.app.BuildConfig
import com.percontext.app.PerContextApplication
import com.percontext.app.MainActivity
import com.percontext.app.R
import com.percontext.app.data.file.PendingAudioRecording
import com.percontext.app.domain.recording.RecordingEvent
import com.percontext.app.core.util.formatDuration
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class RecordingService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var applicationContainer: com.percontext.app.AppContainer
    private var session: RecordingSessionOrchestrator? = null
    private var notificationJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        applicationContainer = (application as PerContextApplication).container
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createNotificationChannel()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_STOP -> session?.requestStop(System.currentTimeMillis()) ?: stopSelf(startId)
            else -> if (session == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        notificationJob?.cancel()
        session?.requestStop(System.currentTimeMillis())
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startRecording() {
        if (session != null) return
        if (!applicationContainer.recordingSessionStore.dispatch(RecordingEvent.StartRequested)) {
            stopSelf()
            return
        }
        try {
            startMicrophoneForeground(buildNotification(getString(R.string.recording_preparing)))
        } catch (error: Exception) {
            onRecordingEvent(RecordingEvent.Failed(error.toUserSafeRecordingError()))
            return
        }

        val recording = RecordingSessionOrchestrator(
            scope = serviceScope,
            ioDispatcher = Dispatchers.IO,
            createTarget = {
                applicationContainer.audioFileStore.createPendingRecording("record_${UUID.randomUUID()}")
            },
            createEngine = ::createEngine,
            persistStoppedRecording = applicationContainer.recordingWriter::store,
            onEvent = ::onRecordingEvent,
        )
        session = recording
        recording.start()
    }

    private fun createEngine(target: PendingAudioRecording): RecordingEngine {
        if (BuildConfig.DEBUG && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return PcmAacRecordingEngine(
                outputFileDescriptor = target.fileDescriptor,
                onInputLevel = applicationContainer.recordingSessionStore::updateInputLevel,
            )
        }
        val recorder = createRecorder()
        return object : RecordingEngine {
            override val failed = CompletableDeferred<Unit>()

            override fun prepare() {
                recorder.apply {
                    setOnErrorListener { _, _, _ -> failed.complete(Unit) }
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioChannels(1)
                    setAudioSamplingRate(44_100)
                    setAudioEncodingBitRate(64_000)
                    setOutputFile(target.fileDescriptor)
                    prepare()
                }
            }

            override fun start() = recorder.start()

            override suspend fun stop() = recorder.stop()

            override fun release() = recorder.release()
        }
    }

    private fun onRecordingEvent(event: RecordingEvent) {
        applicationContainer.recordingSessionStore.dispatch(event)
        when (event) {
            RecordingEvent.StartRequested -> Unit
            is RecordingEvent.Started -> startNotificationTicker(event.startedAtMillis)
            RecordingEvent.StopRequested -> notificationJob?.cancel()
            RecordingEvent.Stored, RecordingEvent.SavePending, is RecordingEvent.Failed -> {
                session = null
                if (serviceScope.isActive) {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun startNotificationTicker(startedAtMillis: Long) {
        notificationJob = serviceScope.launch {
            while (isActive) {
                val elapsed = System.currentTimeMillis() - startedAtMillis
                notificationManager().notify(
                    NOTIFICATION_ID,
                    buildNotification(getString(R.string.recording_elapsed, formatDuration(elapsed))),
                )
                delay(1_000L)
            }
        }
    }

    private fun startMicrophoneForeground(notification: Notification) {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun buildNotification(content: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopRecording = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.recording_notification_title))
            .setContentText(content)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.stop_recording),
                stopRecording,
            )
            .build()
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.recording_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.recording_channel_description)
            setSound(null, null)
        }
        notificationManager().createNotificationChannel(channel)
    }

    private fun notificationManager(): NotificationManager =
        getSystemService(NotificationManager::class.java)

    @Suppress("DEPRECATION")
    private fun createRecorder(): MediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        MediaRecorder(this)
    } else {
        MediaRecorder()
    }

    companion object {
        const val ACTION_START = "com.percontext.app.action.START_RECORDING"
        const val ACTION_STOP = "com.percontext.app.action.STOP_RECORDING"

        private const val NOTIFICATION_CHANNEL_ID = "active_recording"
        private const val NOTIFICATION_ID = 1001
    }
}
