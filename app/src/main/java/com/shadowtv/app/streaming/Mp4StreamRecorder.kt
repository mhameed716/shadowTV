package com.shadowtv.app.streaming

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import java.io.File
import java.nio.ByteBuffer

/**
 * Thread-safe hardware H.264 Video + AAC Audio -> MP4 recorder controlled from the Browser Interface.
 */
class Mp4StreamRecorder(private val context: Context) {

    data class StopResult(
        val success: Boolean,
        val file: File?,
        val fileName: String,
        val durationSec: Long,
        val savedInPhoneGallery: Boolean
    )

    private val lock = Any()

    @Volatile
    private var videoOutputFormat: MediaFormat? = null

    @Volatile
    private var audioOutputFormat: MediaFormat? = null

    @Volatile
    private var activeVideoEncoder: MediaCodec? = null

    private var muxer: MediaMuxer? = null
    private var videoTrackIndex: Int = -1
    private var audioTrackIndex: Int = -1
    private var muxerStarted = false
    private var recordingRequested = false

    private var firstVideoPtsUs: Long = -1L
    private var lastVideoPtsUs: Long = -1L
    private var firstAudioPtsUs: Long = -1L
    private var lastAudioPtsUs: Long = -1L

    private var recordingStartWallMs: Long = 0L
    private var currentTempFile: File? = null

    @Volatile
    var latestCompletedFile: File? = null
        private set

    @Volatile
    var latestCompletedName: String = "shadowTV_recording.mp4"
        private set

    fun attachEncoder(encoder: MediaCodec) {
        activeVideoEncoder = encoder
    }

    fun onVideoOutputFormatChanged(format: MediaFormat) {
        synchronized(lock) {
            videoOutputFormat = format
        }
    }

    fun onAudioOutputFormatChanged(format: MediaFormat) {
        synchronized(lock) {
            audioOutputFormat = format
        }
    }

    fun isRecording(): Boolean = synchronized(lock) { recordingRequested }

    fun getRecordingElapsedSeconds(): Long = synchronized(lock) {
        if (!recordingRequested || recordingStartWallMs == 0L) 0L
        else ((System.currentTimeMillis() - recordingStartWallMs) / 1000L).coerceAtLeast(0L)
    }

    fun startRecording(): Boolean {
        synchronized(lock) {
            if (recordingRequested) return true
            val recordingsDir = File(context.cacheDir, "browser_recordings")
            if (!recordingsDir.exists()) recordingsDir.mkdirs()

            recordingsDir.listFiles()
                ?.sortedByDescending { it.lastModified() }
                ?.drop(3)
                ?.forEach { runCatching { it.delete() } }

            val ts = System.currentTimeMillis()
            val outFile = File(recordingsDir, "shadowTV_rec_$ts.mp4")
            currentTempFile = outFile
            firstVideoPtsUs = -1L
            lastVideoPtsUs = -1L
            firstAudioPtsUs = -1L
            lastAudioPtsUs = -1L
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            recordingStartWallMs = ts
            recordingRequested = true
        }

        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            activeVideoEncoder?.setParameters(params)
        } catch (_: Exception) {
        }
        return true
    }

    fun onEncodedVideoSample(encodedBytes: ByteArray, flags: Int, presentationTimeUs: Long) {
        synchronized(lock) {
            if (!recordingRequested) return
            if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return

            val isKeyFrame = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
            if (!muxerStarted) {
                if (!isKeyFrame) return
                val vFmt = videoOutputFormat ?: activeVideoEncoder?.outputFormat ?: return
                val file = currentTempFile ?: return
                try {
                    val newMuxer = MediaMuxer(
                        file.absolutePath,
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                    )
                    videoTrackIndex = newMuxer.addTrack(vFmt)
                    audioOutputFormat?.let { aFmt ->
                        audioTrackIndex = runCatching { newMuxer.addTrack(aFmt) }.getOrDefault(-1)
                    }
                    newMuxer.start()
                    muxer = newMuxer
                    muxerStarted = true
                    firstVideoPtsUs = presentationTimeUs
                    lastVideoPtsUs = -1L
                } catch (_: Exception) {
                    recordingRequested = false
                    return
                }
            }

            val activeMuxer = muxer ?: return
            if (videoTrackIndex < 0) return

            try {
                var normPts = (presentationTimeUs - firstVideoPtsUs).coerceAtLeast(0L)
                if (normPts <= lastVideoPtsUs) normPts = lastVideoPtsUs + 1000L
                lastVideoPtsUs = normPts

                val byteBuf = ByteBuffer.wrap(encodedBytes)
                val info = MediaCodec.BufferInfo().apply {
                    set(0, encodedBytes.size, normPts, flags)
                }
                activeMuxer.writeSampleData(videoTrackIndex, byteBuf, info)
            } catch (_: Exception) {
            }
        }
    }

    fun onEncodedAudioSample(encodedAac: ByteArray, flags: Int, presentationTimeUs: Long) {
        synchronized(lock) {
            if (!recordingRequested || !muxerStarted) return
            if (audioTrackIndex < 0) return
            if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return

            val activeMuxer = muxer ?: return
            try {
                if (firstAudioPtsUs < 0L) {
                    firstAudioPtsUs = presentationTimeUs
                }
                var normPts = (presentationTimeUs - firstAudioPtsUs).coerceAtLeast(0L)
                if (normPts <= lastAudioPtsUs) normPts = lastAudioPtsUs + 500L
                lastAudioPtsUs = normPts

                val byteBuf = ByteBuffer.wrap(encodedAac)
                val info = MediaCodec.BufferInfo().apply {
                    set(0, encodedAac.size, normPts, flags)
                }
                activeMuxer.writeSampleData(audioTrackIndex, byteBuf, info)
            } catch (_: Exception) {
            }
        }
    }

    fun stopRecording(): StopResult {
        val finishedFile: File?
        val elapsedSec: Long
        val hadFrames: Boolean

        synchronized(lock) {
            if (!recordingRequested) {
                val prev = latestCompletedFile
                return StopResult(
                    success = prev != null && prev.exists(),
                    file = prev,
                    fileName = latestCompletedName,
                    durationSec = 0L,
                    savedInPhoneGallery = false
                )
            }

            recordingRequested = false
            elapsedSec = ((System.currentTimeMillis() - recordingStartWallMs) / 1000L).coerceAtLeast(1L)
            hadFrames = muxerStarted
            finishedFile = currentTempFile

            try {
                if (muxerStarted) {
                    muxer?.stop()
                }
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            muxer = null
            muxerStarted = false
            videoTrackIndex = -1
            audioTrackIndex = -1
            currentTempFile = null
        }

        if (!hadFrames || finishedFile == null || !finishedFile.exists() || finishedFile.length() <= 0L) {
            return StopResult(
                success = false,
                file = null,
                fileName = "",
                durationSec = 0L,
                savedInPhoneGallery = false
            )
        }

        val galleryName = MediaGalleryHelper.saveMp4ToGallery(context, finishedFile)
        val finalName = galleryName ?: "shadowTV_${System.currentTimeMillis()}.mp4"
        latestCompletedFile = finishedFile
        latestCompletedName = finalName

        return StopResult(
            success = true,
            file = finishedFile,
            fileName = finalName,
            durationSec = elapsedSec,
            savedInPhoneGallery = (galleryName != null)
        )
    }
}
