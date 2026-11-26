package com.shadowtv.app.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.shadowtv.app.R
import com.shadowtv.app.dlna.CastSessionManager
import com.shadowtv.app.dlna.DlnaController
import com.shadowtv.app.dlna.DlnaDiscoveryManager
import com.shadowtv.app.dlna.NetworkUtils
import com.shadowtv.app.streaming.AudioStreamCapturer
import com.shadowtv.app.streaming.LiveStreamServer
import com.shadowtv.app.streaming.Mp4StreamRecorder
import com.shadowtv.app.streaming.MpegTsMuxer
import com.shadowtv.app.ui.AppsActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import kotlin.concurrent.thread

class ScreenCastService : Service() {

    companion object {
        const val ACTION_START = "com.shadowtv.app.action.START_CAST"
        const val ACTION_STOP = "com.shadowtv.app.action.STOP_CAST"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "shadowtv_cast_channel"
        private const val NOTIFICATION_ID = 4101
        private const val HTTP_STREAM_PORT = 8765
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var audioCapturer: AudioStreamCapturer? = null
    private var streamServer: LiveStreamServer? = null
    private var mp4Recorder: Mp4StreamRecorder? = null

    @Volatile
    private var encodingActive = false
    private var encoderThread: Thread? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCastingInternal()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCastingInternal()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                createNotificationChannel()
                val notification = buildNotification("جاري تحضير البث المباشر للصورة والصوت…")
                val hasAudioPerm = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val fgsType = if (hasAudioPerm) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    }
                    startForeground(NOTIFICATION_ID, notification, fgsType)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = IntentCompat.getParcelableExtra(
                    intent,
                    EXTRA_RESULT_DATA,
                    Intent::class.java
                )

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    CastSessionManager.updateCastingState(false, "تم إلغاء إذن التقاط الشاشة")
                    stopSelf()
                    return START_NOT_STICKY
                }

                startCaptureAndStream(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    private fun startCaptureAndStream(resultCode: Int, resultData: Intent) {
        stopCastingInternal(notifyTvStop = false)

        val localIp = NetworkUtils.getLocalWifiIpAddress(this)
        if (localIp == null) {
            CastSessionManager.updateCastingState(false, "تعذر العثور على عنوان Wi-Fi للهاتف")
            stopSelf()
            return
        }

        val recorder = Mp4StreamRecorder(applicationContext)
        val server = LiveStreamServer(HTTP_STREAM_PORT, applicationContext, recorder)
        if (!server.start()) {
            CastSessionManager.updateCastingState(false, "تعذر تشغيل خادم البث المحلي")
            stopSelf()
            return
        }
        mp4Recorder = recorder
        streamServer = server

        try {
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpManager.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                CastSessionManager.updateCastingState(false, "فشل بدء جلسة بث الشاشة")
                stopSelf()
                return
            }
            projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            mediaProjection = projection

            val metrics = resources.displayMetrics
            val rawW = metrics.widthPixels
            val rawH = metrics.heightPixels
            val scale = (1280f / maxOf(rawW, rawH).toFloat()).coerceAtMost(1f)
            val width = (((rawW * scale).toInt() / 16) * 16).coerceAtLeast(368)
            val height = (((rawH * scale).toInt() / 16) * 16).coerceAtLeast(640)
            val density = metrics.densityDpi

            val codec = createConfiguredAvcEncoder(width, height)
            val surface = codec.createInputSurface()
            codec.start()
            recorder.attachEncoder(codec)

            encoder = codec
            inputSurface = surface

            virtualDisplay = projection.createVirtualDisplay(
                "shadowTV-Display",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )

            val tsMuxer = MpegTsMuxer(includeAudioInPmt = false)

            // Start synchronized AAC Audio Capturer (Internal / Mic / Mute + Gain Boost)
            val audioCap = AudioStreamCapturer(
                context = applicationContext,
                mediaProjection = projection,
                onFormatChanged = { aFormat ->
                    recorder.onAudioOutputFormatChanged(aFormat)
                },
                onEncodedAac = { rawAac, aFlags, ptsUs ->
                    recorder.onEncodedAudioSample(rawAac, aFlags, ptsUs)
                    val audioTs = tsMuxer.muxAudioAccessUnit(
                        rawAacBytes = rawAac,
                        presentationTimeUs = ptsUs,
                        sampleRate = AudioStreamCapturer.SAMPLE_RATE,
                        channelCount = AudioStreamCapturer.CHANNEL_COUNT
                    )
                    server.pushTsPacketChunk(audioTs, ptsUs, isVideoKeyFrame = false)
                }
            )
            val audioStarted = audioCap.start()
            tsMuxer.includeAudioInPmt = audioStarted
            if (audioStarted) {
                audioCapturer = audioCap
            }

            encodingActive = true
            startEncoderDrainLoop(codec, server, recorder, tsMuxer)

            val tsUrl = "http://$localIp:$HTTP_STREAM_PORT/live.ts"
            val webUrl = "http://$localIp:$HTTP_STREAM_PORT"
            val audioTag = if (audioStarted) "بالصوت والصورة 🔊" else "صورة فقط"

            CastSessionManager.updateCastingState(
                casting = true,
                message = "البث نشط ($audioTag) • $webUrl",
                webUrl = webUrl
            )
            updateNotification("البث نشط ($audioTag) • $webUrl")

            CastSessionManager.pendingPackageToLaunch?.let { pkg ->
                CastSessionManager.pendingPackageToLaunch = null
                launchExternalApp(pkg)
            }

            serviceScope.launch {
                delay(450)
                var targetDevice = CastSessionManager.connectedDevice.value
                if (targetDevice != null) {
                    if (targetDevice.avTransportControlUrl == null) {
                        targetDevice = DlnaDiscoveryManager(this@ScreenCastService)
                            .probeDeviceByIp(targetDevice.ipAddress, targetDevice.name)
                        CastSessionManager.setConnectedDevice(targetDevice)
                    }
                    val result = DlnaController.startLiveStreamOnTv(targetDevice, tsUrl)
                    CastSessionManager.updateCastingState(
                        casting = true,
                        message = "${result.message} ($audioTag)",
                        webUrl = webUrl
                    )
                    updateNotification(result.message)
                }
            }
        } catch (e: Exception) {
            CastSessionManager.updateCastingState(
                casting = false,
                message = "حدث خطأ أثناء تشغيل البث: ${e.localizedMessage ?: "غير معروف"}"
            )
            stopCastingInternal(notifyTvStop = false)
            stopSelf()
        }
    }

    private fun createConfiguredAvcEncoder(width: Int, height: Int): MediaCodec {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)

        fun baseFormat(): MediaFormat {
            return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 2_600_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 25)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
        }

        try {
            val preferred = baseFormat().apply {
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                )
                setInteger(
                    MediaFormat.KEY_LEVEL,
                    MediaCodecInfo.CodecProfileLevel.AVCLevel31
                )
            }
            codec.configure(preferred, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (_: Exception) {
            codec.reset()
            codec.configure(baseFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return codec
    }

    private fun startEncoderDrainLoop(
        codec: MediaCodec,
        server: LiveStreamServer,
        recorder: Mp4StreamRecorder,
        tsMuxer: MpegTsMuxer
    ) {
        encoderThread = thread(name = "shadowTV-avc-mux", isDaemon = true) {
            val bufferInfo = MediaCodec.BufferInfo()
            var basePtsUs = -1L

            while (encodingActive) {
                try {
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, 40_000L)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        recorder.onVideoOutputFormatChanged(codec.outputFormat)
                    } else if (outIndex >= 0) {
                        val outBuf: ByteBuffer? = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val bytes = ByteArray(bufferInfo.size)
                            outBuf.get(bytes)

                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isConfig) {
                                tsMuxer.codecConfigSpsPps = bytes
                            } else {
                                if (basePtsUs < 0L) {
                                    basePtsUs = bufferInfo.presentationTimeUs
                                }
                                val relPtsUs = (bufferInfo.presentationTimeUs - basePtsUs)
                                    .coerceAtLeast(0L)
                                val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                                recorder.onEncodedVideoSample(bytes, bufferInfo.flags, relPtsUs)

                                val tsChunk = tsMuxer.muxVideoAccessUnit(bytes, relPtsUs, isKey)
                                server.pushTsPacketChunk(tsChunk, relPtsUs, isVideoKeyFrame = isKey)
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                } catch (_: Exception) {
                    if (!encodingActive) break
                }
            }
        }
    }

    private fun launchExternalApp(packageName: String) {
        try {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
            }
        } catch (_: Exception) {
        }
    }

    private fun stopCastingInternal(notifyTvStop: Boolean = true) {
        encodingActive = false
        try {
            encoderThread?.join(400)
        } catch (_: Exception) {
        }
        encoderThread = null

        try {
            audioCapturer?.stop()
        } catch (_: Exception) {
        }
        audioCapturer = null

        try {
            mp4Recorder?.stopRecording()
        } catch (_: Exception) {
        }
        mp4Recorder = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null

        try {
            encoder?.stop()
        } catch (_: Exception) {
        }
        try {
            encoder?.release()
        } catch (_: Exception) {
        }
        encoder = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        streamServer?.stop()
        streamServer = null

        if (notifyTvStop) {
            val device = CastSessionManager.connectedDevice.value
            if (device != null) {
                Thread {
                    kotlinx.coroutines.runBlocking {
                        DlnaController.stopStreamOnTv(device)
                    }
                }.start()
            }
            CastSessionManager.updateCastingState(false, "تم إيقاف البث المباشر")
        }
    }

    override fun onDestroy() {
        stopCastingInternal()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "بث الشاشة shadowTV",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار خدمة بث شاشة وصوت الهاتف إلى التلفزيون"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, AppsActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenCastService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tv_cast)
            .setContentTitle("shadowTV — بث الشاشة والصوت")
            .setContentText(statusText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(R.drawable.ic_stop, "إيقاف البث", stopPending)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }
}
