package com.shadowtv.app.streaming

import java.io.ByteArrayOutputStream

/**
 * Pure Kotlin ISO/IEC 13818-1 MPEG-TS Muxer for H.264 Video (PID 0x0100) + ADTS AAC Audio (PID 0x0101).
 * Outputs 188-byte aligned Transport Stream packets compatible with DLNA MediaRenderers (e.g. TUBIO)
 * and Smart TV / Web HLS players.
 */
class MpegTsMuxer(
    @Volatile var includeAudioInPmt: Boolean = true
) {

    companion object {
        const val TS_PACKET_SIZE = 188
        private const val PID_PAT = 0x0000
        private const val PID_PMT = 0x1000
        private const val PID_VIDEO = 0x0100
        private const val PID_AUDIO = 0x0101

        private val AUD_NAL = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte()
        )
    }

    private var patCc = 0
    private var pmtCc = 0
    private var videoCc = 0
    private var audioCc = 0

    @Volatile
    var codecConfigSpsPps: ByteArray? = null

    @Synchronized
    fun muxVideoAccessUnit(
        h264AnnexB: ByteArray,
        presentationTimeUs: Long,
        isKeyFrame: Boolean
    ): ByteArray {
        val out = ByteArrayOutputStream(h264AnnexB.size + 1024)

        if (isKeyFrame) {
            out.write(buildPatPacket())
            out.write(buildPmtPacket(includeAudioInPmt))
        }

        val pts90k = ((presentationTimeUs.coerceAtLeast(0L) * 9L) / 100L) and 0x1FFFFFFFFL
        val pcrBase = (pts90k - 3600L).coerceAtLeast(0L)

        val esBuffer = ByteArrayOutputStream(h264AnnexB.size + 128)
        if (!startsWithAud(h264AnnexB)) {
            esBuffer.write(AUD_NAL)
        }
        if (isKeyFrame) {
            codecConfigSpsPps?.let { cfg ->
                esBuffer.write(ensureAnnexBStartCode(cfg))
            }
        }
        esBuffer.write(ensureAnnexBStartCode(h264AnnexB))
        val esBytes = esBuffer.toByteArray()

        val pesHeader = buildPesHeader(streamId = 0xE0, payloadLength = 0, pts90k = pts90k)
        val pesPayload = ByteArray(pesHeader.size + esBytes.size)
        System.arraycopy(pesHeader, 0, pesPayload, 0, pesHeader.size)
        System.arraycopy(esBytes, 0, pesPayload, pesHeader.size, esBytes.size)

        packetizePesIntoTs(
            out = out,
            pid = PID_VIDEO,
            pesPayload = pesPayload,
            includePcr = true,
            pcrBase90k = pcrBase,
            randomAccess = isKeyFrame,
            nextCc = {
                val cc = videoCc and 0x0F
                videoCc = (videoCc + 1) and 0x0F
                cc
            }
        )
        return out.toByteArray()
    }

    /**
     * Wraps a raw AAC-LC frame in a 7-byte ADTS header (44.1kHz Stereo) and packetizes into MPEG-TS PID 0x0101.
     */
    @Synchronized
    fun muxAudioAccessUnit(
        rawAacBytes: ByteArray,
        presentationTimeUs: Long,
        sampleRate: Int = 44100,
        channelCount: Int = 2
    ): ByteArray {
        if (rawAacBytes.isEmpty()) return ByteArray(0)

        val adtsHeader = buildAdtsHeader(rawAacBytes.size, sampleRate, channelCount)
        val adtsFrame = ByteArray(adtsHeader.size + rawAacBytes.size)
        System.arraycopy(adtsHeader, 0, adtsFrame, 0, adtsHeader.size)
        System.arraycopy(rawAacBytes, 0, adtsFrame, adtsHeader.size, rawAacBytes.size)

        val pts90k = ((presentationTimeUs.coerceAtLeast(0L) * 9L) / 100L) and 0x1FFFFFFFFL
        // Audio PES specifies bounded length = 8 bytes (flags + 5-byte PTS) + ADTS frame bytes
        val pesPacketLen = (8 + adtsFrame.size).coerceAtMost(0xFFFF)
        val pesHeader = buildPesHeader(streamId = 0xC0, payloadLength = pesPacketLen, pts90k = pts90k)

        val pesPayload = ByteArray(pesHeader.size + adtsFrame.size)
        System.arraycopy(pesHeader, 0, pesPayload, 0, pesHeader.size)
        System.arraycopy(adtsFrame, 0, pesPayload, pesHeader.size, adtsFrame.size)

        val out = ByteArrayOutputStream(pesPayload.size + TS_PACKET_SIZE * 2)
        packetizePesIntoTs(
            out = out,
            pid = PID_AUDIO,
            pesPayload = pesPayload,
            includePcr = false,
            pcrBase90k = 0L,
            randomAccess = true,
            nextCc = {
                val cc = audioCc and 0x0F
                audioCc = (audioCc + 1) and 0x0F
                cc
            }
        )
        return out.toByteArray()
    }

    private fun packetizePesIntoTs(
        out: ByteArrayOutputStream,
        pid: Int,
        pesPayload: ByteArray,
        includePcr: Boolean,
        pcrBase90k: Long,
        randomAccess: Boolean,
        nextCc: () -> Int
    ) {
        var offset = 0
        var firstPacket = true
        val packet = ByteArray(TS_PACKET_SIZE)

        while (offset < pesPayload.size) {
            val remaining = pesPayload.size - offset
            packet.fill(0xFF.toByte())

            packet[0] = 0x47
            val pusiBit = if (firstPacket) 0x40 else 0x00
            packet[1] = (pusiBit or ((pid shr 8) and 0x1F)).toByte()
            packet[2] = (pid and 0xFF).toByte()

            if (firstPacket && includePcr) {
                val maxPayloadWithPcr = 184 - 8
                val take = remaining.coerceAtMost(maxPayloadWithPcr)
                val adaptationTotalLen = 184 - take

                packet[3] = (0x30 or nextCc()).toByte()
                packet[4] = (adaptationTotalLen - 1).toByte()
                packet[5] = (if (randomAccess) 0x50 else 0x10).toByte()
                writePcr(packet, 6, pcrBase90k)

                val payloadStart = 4 + adaptationTotalLen
                System.arraycopy(pesPayload, offset, packet, payloadStart, take)
                offset += take
                firstPacket = false
            } else if (remaining >= 184) {
                packet[3] = (0x10 or nextCc()).toByte()
                System.arraycopy(pesPayload, offset, packet, 4, 184)
                offset += 184
                firstPacket = false
            } else {
                val adaptationTotalLen = 184 - remaining
                packet[3] = (0x30 or nextCc()).toByte()
                packet[4] = (adaptationTotalLen - 1).toByte()
                if (adaptationTotalLen >= 2) {
                    packet[5] = (if (firstPacket && randomAccess) 0x40 else 0x00).toByte()
                }
                val payloadStart = 4 + adaptationTotalLen
                System.arraycopy(pesPayload, offset, packet, payloadStart, remaining)
                offset += remaining
                firstPacket = false
            }

            out.write(packet)
        }
    }

    private fun buildAdtsHeader(aacPayloadLength: Int, sampleRate: Int, channelCount: Int): ByteArray {
        val freqIdx = when (sampleRate) {
            48000 -> 3
            44100 -> 4
            32000 -> 5
            24000 -> 6
            16000 -> 8
            else -> 4
        }
        val chanCfg = channelCount.coerceIn(1, 2)
        val fullLength = aacPayloadLength + 7
        val profile = 2 // AAC LC -> (profile - 1) = 1

        val adts = ByteArray(7)
        adts[0] = 0xFF.toByte()
        adts[1] = 0xF1.toByte()
        adts[2] = (((profile - 1) shl 6) or (freqIdx shl 2) or (chanCfg shr 2)).toByte()
        adts[3] = (((chanCfg and 3) shl 6) or ((fullLength shr 11) and 0x03)).toByte()
        adts[4] = ((fullLength shr 3) and 0xFF).toByte()
        adts[5] = (((fullLength and 7) shl 5) or 0x1F).toByte()
        adts[6] = 0xFC.toByte()
        return adts
    }

    private fun buildPatPacket(): ByteArray {
        val pkt = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((PID_PAT shr 8) and 0x1F)).toByte()
        pkt[2] = (PID_PAT and 0xFF).toByte()
        pkt[3] = (0x10 or (patCc and 0x0F)).toByte()
        patCc = (patCc + 1) and 0x0F

        pkt[4] = 0x00

        val section = byteArrayOf(
            0x00,
            0xB0.toByte(), 0x0D,
            0x00, 0x01,
            0xC1.toByte(),
            0x00,
            0x00,
            0x00, 0x01,
            (0xE0 or ((PID_PMT shr 8) and 0x1F)).toByte(),
            (PID_PMT and 0xFF).toByte()
        )
        System.arraycopy(section, 0, pkt, 5, section.size)
        val crc = crc32Mpeg2(section)
        val crcOffset = 5 + section.size
        pkt[crcOffset] = ((crc ushr 24) and 0xFF).toByte()
        pkt[crcOffset + 1] = ((crc ushr 16) and 0xFF).toByte()
        pkt[crcOffset + 2] = ((crc ushr 8) and 0xFF).toByte()
        pkt[crcOffset + 3] = (crc and 0xFF).toByte()
        return pkt
    }

    private fun buildPmtPacket(withAudio: Boolean): ByteArray {
        val pkt = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((PID_PMT shr 8) and 0x1F)).toByte()
        pkt[2] = (PID_PMT and 0xFF).toByte()
        pkt[3] = (0x10 or (pmtCc and 0x0F)).toByte()
        pmtCc = (pmtCc + 1) and 0x0F

        pkt[4] = 0x00

        val section = if (withAudio) {
            byteArrayOf(
                0x02,
                0xB0.toByte(), 0x17, // section_length = 23 (9 header + 10 streams + 4 CRC)
                0x00, 0x01,
                0xC1.toByte(),
                0x00,
                0x00,
                (0xE0 or ((PID_VIDEO shr 8) and 0x1F)).toByte(),
                (PID_VIDEO and 0xFF).toByte(),
                0xF0.toByte(), 0x00,
                // Stream 1: H.264 Video (0x1B)
                0x1B,
                (0xE0 or ((PID_VIDEO shr 8) and 0x1F)).toByte(),
                (PID_VIDEO and 0xFF).toByte(),
                0xF0.toByte(), 0x00,
                // Stream 2: ADTS AAC Audio (0x0F)
                0x0F,
                (0xE0 or ((PID_AUDIO shr 8) and 0x1F)).toByte(),
                (PID_AUDIO and 0xFF).toByte(),
                0xF0.toByte(), 0x00
            )
        } else {
            byteArrayOf(
                0x02,
                0xB0.toByte(), 0x12,
                0x00, 0x01,
                0xC1.toByte(),
                0x00,
                0x00,
                (0xE0 or ((PID_VIDEO shr 8) and 0x1F)).toByte(),
                (PID_VIDEO and 0xFF).toByte(),
                0xF0.toByte(), 0x00,
                0x1B,
                (0xE0 or ((PID_VIDEO shr 8) and 0x1F)).toByte(),
                (PID_VIDEO and 0xFF).toByte(),
                0xF0.toByte(), 0x00
            )
        }

        System.arraycopy(section, 0, pkt, 5, section.size)
        val crc = crc32Mpeg2(section)
        val crcOffset = 5 + section.size
        pkt[crcOffset] = ((crc ushr 24) and 0xFF).toByte()
        pkt[crcOffset + 1] = ((crc ushr 16) and 0xFF).toByte()
        pkt[crcOffset + 2] = ((crc ushr 8) and 0xFF).toByte()
        pkt[crcOffset + 3] = (crc and 0xFF).toByte()
        return pkt
    }

    private fun buildPesHeader(streamId: Int, payloadLength: Int, pts90k: Long): ByteArray {
        val header = ByteArray(14)
        header[0] = 0x00
        header[1] = 0x00
        header[2] = 0x01
        header[3] = (streamId and 0xFF).toByte()
        header[4] = ((payloadLength shr 8) and 0xFF).toByte()
        header[5] = (payloadLength and 0xFF).toByte()
        header[6] = 0x84.toByte()
        header[7] = 0x80.toByte()
        header[8] = 0x05

        header[9] = (0x20L or (((pts90k shr 30) and 0x07L) shl 1) or 0x01L).toByte()
        header[10] = ((pts90k shr 22) and 0xFFL).toByte()
        header[11] = ((((pts90k shr 15) and 0x7FL) shl 1) or 0x01L).toByte()
        header[12] = ((pts90k shr 7) and 0xFFL).toByte()
        header[13] = (((pts90k and 0x7FL) shl 1) or 0x01L).toByte()
        return header
    }

    private fun writePcr(buf: ByteArray, offset: Int, pcrBase90k: Long) {
        val base = pcrBase90k and 0x1FFFFFFFFL
        buf[offset] = ((base shr 25) and 0xFFL).toByte()
        buf[offset + 1] = ((base shr 17) and 0xFFL).toByte()
        buf[offset + 2] = ((base shr 9) and 0xFFL).toByte()
        buf[offset + 3] = ((base shr 1) and 0xFFL).toByte()
        buf[offset + 4] = ((((base and 0x01L) shl 7) or 0x7EL)).toByte()
        buf[offset + 5] = 0x00
    }

    private fun startsWithAud(data: ByteArray): Boolean {
        if (data.size >= 5 && data[0] == 0.toByte() && data[1] == 0.toByte()) {
            if (data[2] == 1.toByte() && (data[3].toInt() and 0x1F) == 9) return true
            if (data[2] == 0.toByte() && data[3] == 1.toByte() && (data[4].toInt() and 0x1F) == 9) return true
        }
        return false
    }

    private fun ensureAnnexBStartCode(data: ByteArray): ByteArray {
        if (data.size >= 4 &&
            data[0] == 0.toByte() &&
            data[1] == 0.toByte() &&
            ((data[2] == 0.toByte() && data[3] == 1.toByte()) || data[2] == 1.toByte())
        ) {
            return data
        }
        val prefixed = ByteArray(data.size + 4)
        prefixed[3] = 1
        System.arraycopy(data, 0, prefixed, 4, data.size)
        return prefixed
    }

    private fun crc32Mpeg2(data: ByteArray): Int {
        var crc = -1
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            for (bit in 0 until 8) {
                crc = if ((crc and -0x80000000) != 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }
}
