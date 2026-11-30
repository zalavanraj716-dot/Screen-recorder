package com.example.screenrecorder

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ScreenRecordService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        const val EXTRA_AUDIO = "EXTRA_AUDIO"
        const val EXTRA_QUALITY = "EXTRA_QUALITY"
        const val EXTRA_FPS = "EXTRA_FPS"
        const val EXTRA_CODEC = "EXTRA_CODEC"

        private const val CHANNEL_ID = "screen_recorder_channel"
        private const val NOTIFICATION_ID = 101

        @Volatile
        var isRecording: Boolean = false
        var onStateChanged: ((Boolean) -> Unit)? = null
    }

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaRecorder: MediaRecorder? = null
    private var outputUri: Uri? = null
    private var fileDescriptor: ParcelFileDescriptor? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!isRecording) {
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_RESULT_DATA)
                    }
                    val recordAudio = intent.getBooleanExtra(EXTRA_AUDIO, RecorderPrefs.isAudioEnabled(this))
                    val quality = intent.getStringExtra(EXTRA_QUALITY) ?: RecorderPrefs.getQuality(this)
                    val fps = intent.getIntExtra(EXTRA_FPS, RecorderPrefs.getFps(this))
                    val codec = intent.getStringExtra(EXTRA_CODEC) ?: RecorderPrefs.getCodec(this)

                    if (resultCode == Activity.RESULT_OK && resultData != null) {
                        startRecording(resultCode, resultData, recordAudio, quality, fps, codec)
                    } else {
                        stopSelf()
                    }
                }
            }
            ACTION_STOP -> {
                stopRecording()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(
        resultCode: Int,
        resultData: Intent,
        recordAudio: Boolean,
        quality: String,
        fps: Int,
        codec: String
    ) {
        try {
            createNotificationChannel()

            val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && recordAudio) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }

            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                createNotification(quality, fps, codec),
                serviceType
            )

            val metrics = resources.displayMetrics
            val density = metrics.densityDpi
            val shortSide = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
            val targetShort = if (quality == "720p") 720 else 1080
            val scale = minOf(1f, targetShort.toFloat() / shortSide.toFloat())

            val width = (((metrics.widthPixels * scale).toInt() / 16) * 16).coerceAtLeast(16)
            val height = (((metrics.heightPixels * scale).toInt() / 16) * 16).coerceAtLeast(16)

            val baseBitrate = if (quality == "720p") 4_000_000 else 8_000_000
            val fpsMultiplier = fps.toDouble() / 30.0
            val codecMultiplier = if (codec == "HEVC") 0.75 else 1.0
            val videoBitrate = (baseBitrate * fpsMultiplier * codecMultiplier)
                .toInt()
                .coerceIn(2_500_000, 24_000_000)

            val videoEncoder = if (codec == "HEVC") {
                MediaRecorder.VideoEncoder.HEVC
            } else {
                MediaRecorder.VideoEncoder.H264
            }

            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            if (recordAudio) {
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)

            setupOutputFile(recorder, quality, fps, codec)

            recorder.setVideoSize(width, height)
            recorder.setVideoEncoder(videoEncoder)
            if (recordAudio) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioEncodingBitRate(128_000)
                recorder.setAudioSamplingRate(44_100)
            }
            recorder.setVideoEncodingBitRate(videoBitrate)
            recorder.setVideoFrameRate(fps)
            recorder.prepare()
            mediaRecorder = recorder

            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    stopRecording()
                }
            }
            projectionCallback = callback
            mediaProjection?.registerCallback(callback, Handler(Looper.getMainLooper()))

            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "ScreenRecorderDisplay",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                recorder.surface,
                null,
                null
            )

            recorder.start()
            isRecording = true
            onStateChanged?.invoke(true)
            requestTileUpdate()
        } catch (e: Exception) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    this,
                    "Error ($quality ${fps}fps $codec): ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
            stopRecording()
        }
    }

    private fun setupOutputFile(recorder: MediaRecorder, quality: String, fps: Int, codec: String) {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val safeCodec = codec.replace(".", "")
        val fileName = "Rec_${quality}_${fps}fps_${safeCodec}_$timestamp.mp4"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/ScreenRecorder"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore file create na thai")
            outputUri = uri
            val pfd = contentResolver.openFileDescriptor(uri, "w")
                ?: throw IllegalStateException("File descriptor open na thayu")
            fileDescriptor = pfd
            recorder.setOutputFile(pfd.fileDescriptor)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "ScreenRecorder"
            )
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            recorder.setOutputFile(file.absolutePath)
        }
    }

    private fun stopRecording() {
        val wasRecording = isRecording
        isRecording = false
        onStateChanged?.invoke(false)
        requestTileUpdate()

        try {
            if (wasRecording) {
                mediaRecorder?.stop()
            }
        } catch (_: Exception) {
        }

        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null

        virtualDisplay?.release()
        virtualDisplay = null

        projectionCallback?.let { cb ->
            try {
                mediaProjection?.unregisterCallback(cb)
            } catch (_: Exception) {
            }
        }
        projectionCallback = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        try {
            fileDescriptor?.close()
        } catch (_: Exception) {
        }
        fileDescriptor = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            outputUri?.let { uri ->
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, values, null, null)
            }
        }
        outputUri = null

        if (wasRecording) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(this, "Video Gallery ma save thai gayo!", Toast.LENGTH_SHORT).show()
            }
        }

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun requestTileUpdate() {
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, ScreenRecordTileService::class.java)
            )
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Screen Recorder",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(quality: String, fps: Int, codec: String): Notification {
        val stopIntent = Intent(this, ScreenRecordService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Recording ($quality • ${fps}fps • $codec)")
            .setContentText("Bandh karva mate Stop par tap karo")
            .setSmallIcon(R.drawable.ic_tile_record)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .build()
    }

    override fun onDestroy() {
        stopRecording()
        super.onDestroy()
    }
}
