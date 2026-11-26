package com.shadowtv.app.streaming

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.Manifest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.content.ContextCompat
import com.shadowtv.app.dlna.AudioSourceMode
import com.shadowtv.app.dlna.CastSessionManager
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Captures internal phone audio (Android 10+ AudioPlaybackCapture), microphone, or clean silence (Mute),
 * applies real-time PCM volume boost, and encodes into hardware AAC-LC (44.1kHz Stereo 128kbps).
 * Supports hot-switching audio sources live without interrupting the video/DLNA session!
 */
class AudioStreamCapturer(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onFormatChanged: (MediaFormat) -> Unit,
    private val onEncodedAac: (ByteArray, Int, Long) -> Unit
) {

    companion object {
        const val SAMPLE_RATE = 44100
        const val CHANNEL_COUNT = 2
        const val BIT_RATE = 128_000
        private const val BYTES_PER_FRAME = CHANNEL_COUNT * 2 // 16-bit stereo = 4 bytes/sample-frame
        private const val PCM_CHUNK_BYTES = 4096 // 1024 stereo frames (~23.2ms)
    }

    @Volatile
    private var running = false

    private var audioCodec: MediaCodec? = null
    private var captureThread: Thread? = null
    private var drainThread: Thread? = null

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }

        return try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                SAMPLE_RATE,
                CHANNEL_COUNT
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }

            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            audioCodec = codec
            running = true

            startPcmFeedLoop(codec)
            startCodecDrainLoop(codec)
            true
        } catch (_: Exception) {
            stop()
            false
        }
    }

    fun stop() {
        running = false
        try {
            captureThread?.join(400)
        } catch (_: Exception) {
        }
        captureThread = null

        try {
            drainThread?.join(400)
        } catch (_: Exception) {
        }
        drainThread = null

        try {
            audioCodec?.stop()
        } catch (_: Exception) {
        }
        try {
            audioCodec?.release()
        } catch (_: Exception) {
        }
        audioCodec = null
    }

    private fun startPcmFeedLoop(codec: MediaCodec) {
        captureThread = thread(name = "shadowTV-audio-pcm", isDaemon = true) {
            var activeMode: AudioSourceMode? = null
            var activeRecord: AudioRecord? = null
            val pcmBuffer = ByteArray(PCM_CHUNK_BYTES)
            val silenceBuffer = ByteArray(PCM_CHUNK_BYTES)
            var totalSampleFramesSent = 0L

            try {
                while (running) {
                    val desiredMode = CastSessionManager.audioSourceMode.value
                    if (desiredMode != activeMode) {
                        releaseAudioRecordSafely(activeRecord)
                        activeRecord = if (desiredMode == AudioSourceMode.MUTE) {
                            null
                        } else {
                            createAudioRecordForMode(desiredMode)
                        }
                        activeMode = desiredMode
                    }

                    val bytesRead: Int
                    if (activeMode == AudioSourceMode.MUTE || activeRecord == null) {
                        // Feed continuous real-time silence (~23ms) so TV AAC decoder never stalls
                        Thread.sleep(22)
                        System.arraycopy(silenceBuffer, 0, pcmBuffer, 0, PCM_CHUNK_BYTES)
                        bytesRead = PCM_CHUNK_BYTES
                    } else {
                        val r = activeRecord.read(pcmBuffer, 0, PCM_CHUNK_BYTES)
                        if (r > 0) {
                            val gainPct = CastSessionManager.audioGainPercent.value
                            if (gainPct != 100) {
                                applyPcmGain16Bit(pcmBuffer, r, gainPct)
                            }
                            bytesRead = r
                        } else {
                            Thread.sleep(15)
                            System.arraycopy(silenceBuffer, 0, pcmBuffer, 0, PCM_CHUNK_BYTES)
                            bytesRead = PCM_CHUNK_BYTES
                        }
                    }

                    val inIndex = try {
                        codec.dequeueInputBuffer(20_000L)
                    } catch (_: Exception) {
                        -1
                    }

                    if (inIndex >= 0) {
                        val inBuf: ByteBuffer? = codec.getInputBuffer(inIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val toCopy = bytesRead.coerceAtMost(inBuf.remaining())
                            inBuf.put(pcmBuffer, 0, toCopy)
                            val ptsUs = (totalSampleFramesSent * 1_000_000L) / SAMPLE_RATE
                            totalSampleFramesSent += (toCopy / BYTES_PER_FRAME)
                            codec.queueInputBuffer(inIndex, 0, toCopy, ptsUs, 0)
                        }
                    }
                }
            } finally {
                releaseAudioRecordSafely(activeRecord)
            }
        }
    }

    private fun startCodecDrainLoop(codec: MediaCodec) {
        drainThread = thread(name = "shadowTV-audio-aac", isDaemon = true) {
            val info = MediaCodec.BufferInfo()
            while (running) {
                try {
                    val outIndex = codec.dequeueOutputBuffer(info, 30_000L)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        onFormatChanged(codec.outputFormat)
                    } else if (outIndex >= 0) {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && info.size > 0) {
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isConfig) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val rawAac = ByteArray(info.size)
                                outBuf.get(rawAac)
                                onEncodedAac(rawAac, info.flags, info.presentationTimeUs.coerceAtLeast(0L))
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecordForMode(mode: AudioSourceMode): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(PCM_CHUNK_BYTES * 2)

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        // 1. Try Internal AudioPlaybackCapture on Android 10+ (API 29+)
        if (mode == AudioSourceMode.INTERNAL && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val rec = AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()

                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec.startRecording()
                    return rec
                } else {
                    rec.release()
                }
            } catch (_: Exception) {
            }
        }

        // 2. Microphone (selected explicitly or fallback for Android 7-9)
        return try {
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec.startRecording()
                rec
            } else {
                rec.release()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun releaseAudioRecordSafely(record: AudioRecord?) {
        if (record == null) return
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop()
            }
        } catch (_: Exception) {
        }
        try {
            record.release()
        } catch (_: Exception) {
        }
    }

    private fun applyPcmGain16Bit(pcm: ByteArray, length: Int, gainPercent: Int) {
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt() // signed high byte
            val sample = (hi shl 8) or lo
            val boosted = ((sample * gainPercent) / 100).coerceIn(-32768, 32767)
            pcm[i] = (boosted and 0xFF).toByte()
            pcm[i + 1] = ((boosted shr 8) and 0xFF).toByte()
            i += 2
        }
    }
}
