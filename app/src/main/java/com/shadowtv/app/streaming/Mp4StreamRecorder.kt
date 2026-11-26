package com.shadowtv.app.streaming

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import java.io.File
import java.nio.ByteBuffer

/**
 * Thread-safe hardware H.264 -> MP4 recorder controlled from the Browser Interface (`LiveStreamServer`).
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
    private var outputFormat: MediaFormat? = null

    @Volatile
    private var activeEncoder: MediaCodec? = null

    private var muxer: MediaMuxer? = null
    private var videoTrackIndex: Int = -1
    private var muxerStarted = false
    private var recordingRequested = false
    private var firstFramePtsUs: Long = -1L
    private var recordingStartWallMs: Long = 0L
    private var currentTempFile: File? = null

    @Volatile
    var latestCompletedFile: File? = null
        private set

    @Volatile
    var latestCompletedName: String = "shadowTV_recording.mp4"
        private set

    fun attachEncoder(encoder: MediaCodec) {
        activeEncoder = encoder
    }

    fun onOutputFormatChanged(format: MediaFormat) {
        synchronized(lock) {
            outputFormat = format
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

            // Clean old temp files keeping only the latest 3
            recordingsDir.listFiles()
                ?.sortedByDescending { it.lastModified() }
                ?.drop(3)
                ?.forEach { runCatching { it.delete() } }

            val ts = System.currentTimeMillis()
            val outFile = File(recordingsDir, "shadowTV_rec_$ts.mp4")
            currentTempFile = outFile
            firstFramePtsUs = -1L
            videoTrackIndex = -1
            muxerStarted = false
            recordingStartWallMs = ts
            recordingRequested = true
        }

        // Request immediate IDR Sync Frame so MP4 recording begins within <40ms
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            activeEncoder?.setParameters(params)
        } catch (_: Exception) {
        }
        return true
    }

    fun onEncodedSample(encodedBytes: ByteArray, flags: Int, presentationTimeUs: Long) {
        synchronized(lock) {
            if (!recordingRequested) return
            val isConfig = (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (isConfig) return

            val isKeyFrame = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
            if (!muxerStarted) {
                if (!isKeyFrame) return
                val fmt = outputFormat ?: activeEncoder?.outputFormat ?: return
                val file = currentTempFile ?: return
                try {
                    val newMuxer = MediaMuxer(
                        file.absolutePath,
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                    )
                    videoTrackIndex = newMuxer.addTrack(fmt)
                    newMuxer.start()
                    muxer = newMuxer
                    muxerStarted = true
                    firstFramePtsUs = presentationTimeUs
                } catch (_: Exception) {
                    recordingRequested = false
                    return
                }
            }

            val activeMuxer = muxer ?: return
            if (videoTrackIndex < 0) return

            try {
                val normalizedPtsUs = (presentationTimeUs - firstFramePtsUs).coerceAtLeast(0L)
                val byteBuf = ByteBuffer.wrap(encodedBytes)
                val info = MediaCodec.BufferInfo().apply {
                    set(0, encodedBytes.size, normalizedPtsUs, flags)
                }
                activeMuxer.writeSampleData(videoTrackIndex, byteBuf, info)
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
