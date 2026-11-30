package com.example.screenrecorder

import android.Manifest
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
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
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
import android.view.Surface
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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
        private const val AUDIO_SAMPLE_RATE = 44_100
        private const val AUDIO_BITRATE = 128_000

        @Volatile
        var isRecording: Boolean = false

        @Volatile
        var activeStatusText: String = "Recording..."

        var onStateChanged: ((Boolean) -> Unit)? = null
    }

    private val isRunning = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)
    private val muxerLock = Object()

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var videoCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var mediaMuxer: MediaMuxer? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var expectAudioTrack = false

    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    private var outputUri: Uri? = null
    private var fileDescriptor: ParcelFileDescriptor? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!isRecording && !isStopping.get()) {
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
                stopRecordingAsync()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(
        resultCode: Int,
        resultData: Intent,
        recordAudio: Boolean,
        quality: String,
        requestedFps: Int,
        requestedCodec: String
    ) {
        try {
            createNotificationChannel()

            val hasMicPermission = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val enableAudio = recordAudio && hasMicPermission

            val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && enableAudio) {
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
                createNotification(quality, requestedFps, requestedCodec),
                serviceType
            )

            // 1. Exact Codec (HEVC or H.264) select karo
            val wantHevc = requestedCodec.equals("HEVC", ignoreCase = true)
            var actualMime = if (wantHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            var actualCodecLabel = if (wantHevc) "HEVC" else "H.264"
            var encoderInfo = findVideoEncoder(actualMime)

            if (encoderInfo == null && wantHevc) {
                actualMime = MediaFormat.MIMETYPE_VIDEO_AVC
                actualCodecLabel = "H.264"
                encoderInfo = findVideoEncoder(actualMime)
                showToast("AA phone ma HEVC encoder nathi, H.264 vaprayu")
            }
            if (encoderInfo == null) {
                throw IllegalStateException("Video encoder malyo nahi")
            }

            // 2. Resolution ane Hardware Supported FPS check karo
            val metrics = resources.displayMetrics
            val density = metrics.densityDpi
            val shortSide = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
            val targetShort = if (quality == "720p") 720 else 1080
            var scale = minOf(1f, targetShort.toFloat() / shortSide.toFloat())

            val videoCaps = encoderInfo.getCapabilitiesForType(actualMime).videoCapabilities
            val wAlign = maxOf(16, videoCaps.widthAlignment)
            val hAlign = maxOf(16, videoCaps.heightAlignment)

            var width = (((metrics.widthPixels * scale).toInt() / wAlign) * wAlign).coerceAtLeast(wAlign)
            var height = (((metrics.heightPixels * scale).toInt() / hAlign) * hAlign).coerceAtLeast(hAlign)

            while (!isSizeValid(videoCaps, width, height) && scale > 0.35f) {
                scale *= 0.9f
                width = (((metrics.widthPixels * scale).toInt() / wAlign) * wAlign).coerceAtLeast(wAlign)
                height = (((metrics.heightPixels * scale).toInt() / hAlign) * hAlign).coerceAtLeast(hAlign)
            }

            var actualFps = requestedFps
            try {
                val maxFps = when {
                    videoCaps.isSizeSupported(width, height) ->
                        videoCaps.getSupportedFrameRatesFor(width, height).upper.toInt()
                    videoCaps.isSizeSupported(height, width) ->
                        videoCaps.getSupportedFrameRatesFor(height, width).upper.toInt()
                    else -> requestedFps
                }
                if (actualFps > maxFps && maxFps >= 25) {
                    actualFps = maxFps
                    showToast("$quality ma max ${actualFps} FPS support che")
                }
            } catch (_: Exception) {
            }

            val baseBitrate = if (quality == "720p") 4_500_000 else 8_500_000
            val fpsFactor = actualFps.toDouble() / 30.0
            val codecFactor = if (actualCodecLabel == "HEVC") 0.75 else 1.0
            val videoBitrate = (baseBitrate * fpsFactor * codecFactor)
                .toInt()
                .coerceIn(2_500_000, 24_000_000)

            // 3. Video MediaCodec configure karo (exact FPS control sathe)
            val vCodec = MediaCodec.createByCodecName(encoderInfo.name)
            try {
                vCodec.configure(
                    buildVideoFormat(actualMime, width, height, videoBitrate, actualFps, includeOperatingRate = true),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
            } catch (_: Exception) {
                vCodec.reset()
                vCodec.configure(
                    buildVideoFormat(actualMime, width, height, videoBitrate, actualFps, includeOperatingRate = false),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
            }

            val surface = vCodec.createInputSurface()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    surface.setFrameRate(
                        actualFps.toFloat(),
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                    )
                } catch (_: Exception) {
                }
            }
            vCodec.start()
            videoCodec = vCodec
            inputSurface = surface

            // 4. Optional Mic Audio (AAC MediaCodec + AudioRecord)
            expectAudioTrack = false
            if (enableAudio) {
                setupAudioCapture()
            }

            // 5. MediaMuxer MP4 output create karo
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            mediaMuxer = createMuxer(quality, actualFps, actualCodecLabel)

            // 6. MediaProjection & VirtualDisplay
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    stopRecordingAsync()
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
                surface,
                null,
                null
            )

            // 7. Recording Threads start karo
            isRunning.set(true)
            isRecording = true
            activeStatusText = "Recording ($quality • ${actualFps}fps • $actualCodecLabel)"
            updateNotification(quality, actualFps, actualCodecLabel)
            onStateChanged?.invoke(true)
            requestTileUpdate()

            videoThread = Thread({ runVideoDrainLoop() }, "VideoDrainThread").apply { start() }
            if (expectAudioTrack) {
                audioThread = Thread({ runAudioLoop() }, "AudioEncodeThread").apply { start() }
            }
        } catch (e: Exception) {
            showToast("Recording error: ${e.message}")
            stopRecordingAsync()
        }
    }

    private fun buildVideoFormat(
        mime: String,
        width: Int,
        height: Int,
        bitrate: Int,
        fps: Int,
        includeOperatingRate: Boolean
    ): MediaFormat {
        return MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / fps)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setFloat("max-fps-to-encoder", fps.toFloat())
            }
            if (includeOperatingRate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
            }
        }
    }

    private fun isSizeValid(
        caps: MediaCodecInfo.VideoCapabilities,
        width: Int,
        height: Int
    ): Boolean {
        return caps.isSizeSupported(width, height) || caps.isSizeSupported(height, width)
    }

    private fun findVideoEncoder(mimeType: String): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        var softwareFallback: MediaCodecInfo? = null
        for (info in list) {
            if (!info.isEncoder) continue
            if (info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }) {
                val isSoftware = info.name.startsWith("OMX.google.", true) ||
                    info.name.startsWith("c2.android.", true)
                if (!isSoftware) {
                    return info
                } else if (softwareFallback == null) {
                    softwareFallback = info
                }
            }
        }
        return softwareFallback
    }

    private fun setupAudioCapture() {
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return

            val bufSize = maxOf(minBuf * 2, 4096)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return
            }

            val aFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                AUDIO_SAMPLE_RATE,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufSize)
            }

            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            recorder.startRecording()

            audioRecord = recorder
            audioCodec = aCodec
            expectAudioTrack = true
        } catch (_: Exception) {
            try {
                audioRecord?.release()
            } catch (_: Exception) {
            }
            try {
                audioCodec?.release()
            } catch (_: Exception) {
            }
            audioRecord = null
            audioCodec = null
            expectAudioTrack = false
        }
    }

    private fun createMuxer(quality: String, fps: Int, codecLabel: String): MediaMuxer {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val safeCodec = codecLabel.replace(".", "")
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
            val pfd = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("File descriptor open na thayu")
            fileDescriptor = pfd
            return MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "ScreenRecorder"
            )
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            return MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
    }

    private fun runVideoDrainLoop() {
        val codec = videoCodec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var firstPtsUs = -1L
        var lastPtsUs = -1L

        while (true) {
            val outIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, 20_000L)
            } catch (_: Exception) {
                break
            }

            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!isRunning.get()) break
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    val muxer = mediaMuxer
                    if (muxer != null && videoTrackIndex < 0) {
                        videoTrackIndex = muxer.addTrack(codec.outputFormat)
                        tryStartMuxerLocked()
                    }
                }
            } else if (outIndex >= 0) {
                val encodedData = codec.getOutputBuffer(outIndex)
                if (encodedData != null) {
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0
                    }

                    if (bufferInfo.size > 0) {
                        waitForMuxerStart()
                        if (muxerStarted) {
                            if (firstPtsUs < 0L) firstPtsUs = bufferInfo.presentationTimeUs
                            var pts = (bufferInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                            if (pts <= lastPtsUs) pts = lastPtsUs + 1L
                            lastPtsUs = pts

                            val writeInfo = MediaCodec.BufferInfo().apply {
                                set(bufferInfo.offset, bufferInfo.size, pts, bufferInfo.flags)
                            }

                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)

                            synchronized(muxerLock) {
                                if (muxerStarted && videoTrackIndex >= 0) {
                                    try {
                                        mediaMuxer?.writeSampleData(videoTrackIndex, encodedData, writeInfo)
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                        }
                    }
                }
                try {
                    codec.releaseOutputBuffer(outIndex, false)
                } catch (_: Exception) {
                    break
                }
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    private fun runAudioLoop() {
        val recorder = audioRecord ?: return
        val codec = audioCodec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        val pcmChunk = ByteArray(2048)
        var totalSamples = 0L
        var lastPtsUs = -1L
        var eosQueued = false

        while (true) {
            if (!eosQueued) {
                val inIndex = try {
                    codec.dequeueInputBuffer(10_000L)
                } catch (_: Exception) {
                    -1
                }
                if (inIndex >= 0) {
                    val inBuf = codec.getInputBuffer(inIndex)
                    if (inBuf != null) {
                        inBuf.clear()
                        if (isRunning.get()) {
                            val readBytes = recorder.read(pcmChunk, 0, minOf(pcmChunk.size, inBuf.capacity()))
                            if (readBytes > 0) {
                                inBuf.put(pcmChunk, 0, readBytes)
                                val ptsUs = (totalSamples * 1_000_000L) / AUDIO_SAMPLE_RATE
                                totalSamples += (readBytes / 2)
                                codec.queueInputBuffer(inIndex, 0, readBytes, ptsUs, 0)
                            } else {
                                codec.queueInputBuffer(inIndex, 0, 0, 0, 0)
                            }
                        } else {
                            val ptsUs = (totalSamples * 1_000_000L) / AUDIO_SAMPLE_RATE
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                ptsUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            eosQueued = true
                        }
                    }
                }
            }

            var reachedEos = false
            while (true) {
                val outIndex = try {
                    codec.dequeueOutputBuffer(bufferInfo, if (eosQueued) 10_000L else 0L)
                } catch (_: Exception) {
                    reachedEos = true
                    break
                }

                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(muxerLock) {
                        val muxer = mediaMuxer
                        if (muxer != null && audioTrackIndex < 0) {
                            audioTrackIndex = muxer.addTrack(codec.outputFormat)
                            tryStartMuxerLocked()
                        }
                    }
                } else if (outIndex >= 0) {
                    val encodedData = codec.getOutputBuffer(outIndex)
                    if (encodedData != null) {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            bufferInfo.size = 0
                        }
                        if (bufferInfo.size > 0) {
                            waitForMuxerStart()
                            if (muxerStarted) {
                                var pts = bufferInfo.presentationTimeUs.coerceAtLeast(0L)
                                if (pts <= lastPtsUs) pts = lastPtsUs + 1L
                                lastPtsUs = pts

                                val writeInfo = MediaCodec.BufferInfo().apply {
                                    set(bufferInfo.offset, bufferInfo.size, pts, bufferInfo.flags)
                                }
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)

                                synchronized(muxerLock) {
                                    if (muxerStarted && audioTrackIndex >= 0) {
                                        try {
                                            mediaMuxer?.writeSampleData(audioTrackIndex, encodedData, writeInfo)
                                        } catch (_: Exception) {
                                        }
                                    }
                                }
                            }
                        }
                    }
                    try {
                        codec.releaseOutputBuffer(outIndex, false)
                    } catch (_: Exception) {
                        reachedEos = true
                        break
                    }
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        reachedEos = true
                        break
                    }
                }
            }

            if (reachedEos) break
        }
    }

    private fun tryStartMuxerLocked() {
        val muxer = mediaMuxer ?: return
        val ready = videoTrackIndex >= 0 && (!expectAudioTrack || audioTrackIndex >= 0)
        if (ready && !muxerStarted) {
            muxer.start()
            muxerStarted = true
            muxerLock.notifyAll()
        }
    }

    private fun waitForMuxerStart() {
        synchronized(muxerLock) {
            val deadline = System.currentTimeMillis() + 1500L
            while (!muxerStarted && isRunning.get() && System.currentTimeMillis() < deadline) {
                try {
                    muxerLock.wait(100L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun stopRecordingAsync() {
        if (!isStopping.compareAndSet(false, true)) return

        val wasRecording = isRecording
        isRunning.set(false)
        isRecording = false
        onStateChanged?.invoke(false)
        requestTileUpdate()

        Thread({
            synchronized(muxerLock) {
                muxerLock.notifyAll()
            }

            try {
                videoCodec?.signalEndOfInputStream()
            } catch (_: Exception) {
            }

            try {
                videoThread?.join(2500L)
            } catch (_: Exception) {
            }
            videoThread = null

            try {
                audioThread?.join(2000L)
            } catch (_: Exception) {
            }
            audioThread = null

            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
            try {
                audioRecord?.release()
            } catch (_: Exception) {
            }
            audioRecord = null

            try {
                audioCodec?.stop()
            } catch (_: Exception) {
            }
            try {
                audioCodec?.release()
            } catch (_: Exception) {
            }
            audioCodec = null

            try {
                virtualDisplay?.release()
            } catch (_: Exception) {
            }
            virtualDisplay = null

            try {
                videoCodec?.stop()
            } catch (_: Exception) {
            }
            try {
                videoCodec?.release()
            } catch (_: Exception) {
            }
            videoCodec = null

            try {
                inputSurface?.release()
            } catch (_: Exception) {
            }
            inputSurface = null

            synchronized(muxerLock) {
                try {
                    if (muxerStarted) {
                        mediaMuxer?.stop()
                    }
                } catch (_: Exception) {
                }
                try {
                    mediaMuxer?.release()
                } catch (_: Exception) {
                }
                mediaMuxer = null
                muxerStarted = false
                videoTrackIndex = -1
                audioTrackIndex = -1
            }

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
                    try {
                        val values = ContentValues().apply {
                            put(MediaStore.Video.Media.IS_PENDING, 0)
                        }
                        contentResolver.update(uri, values, null, null)
                    } catch (_: Exception) {
                    }
                }
            }
            outputUri = null

            if (wasRecording) {
                showToast("Video Gallery ma save thai gayo!")
            }

            Handler(Looper.getMainLooper()).post {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                isStopping.set(false)
                stopSelf()
            }
        }, "StopRecorderThread").start()
    }

    private fun showToast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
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

    private fun updateNotification(quality: String, fps: Int, codec: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, createNotification(quality, fps, codec))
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
        stopRecordingAsync()
        super.onDestroy()
    }
}
