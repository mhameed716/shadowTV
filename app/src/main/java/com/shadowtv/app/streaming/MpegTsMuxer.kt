package com.shadowtv.app.streaming

import java.io.ByteArrayOutputStream

/**
 * Pure Kotlin ISO/IEC 13818-1 MPEG-TS Muxer for H.264 (AVC Annex-B) live video streaming.
 * Outputs 188-byte aligned Transport Stream packets compatible with DLNA MediaRenderers (e.g. TUBIO)
 * and HLS players.
 */
class MpegTsMuxer {

    companion object {
        const val TS_PACKET_SIZE = 188
        private const val PID_PAT = 0x0000
        private const val PID_PMT = 0x1000
        private const val PID_VIDEO = 0x0100

        private val AUD_NAL = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte()
        )
    }

    private var patCc = 0
    private var pmtCc = 0
    private var videoCc = 0

    @Volatile
    var codecConfigSpsPps: ByteArray? = null

    @Synchronized
    fun muxAccessUnit(
        h264AnnexB: ByteArray,
        presentationTimeUs: Long,
        isKeyFrame: Boolean
    ): ByteArray {
        val out = ByteArrayOutputStream(h264AnnexB.size + 1024)

        // Emit PAT + PMT before every keyframe so any new DLNA / HLS client locks immediately
        if (isKeyFrame) {
            out.write(buildPatPacket())
            out.write(buildPmtPacket())
        }

        val pts90k = ((presentationTimeUs.coerceAtLeast(0L) * 9L) / 100L) and 0x1FFFFFFFFL
        // Keep PCR slightly behind PTS (by ~40ms = 3600 ticks) so hardware TV decoders never underflow
        val pcrBase = (pts90k - 3600L).coerceAtLeast(0L)

        // Assemble Elementary Stream Access Unit: AUD + [SPS/PPS on keyframe] + Frame NALs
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

        // Wrap in PES packet
        val pesHeader = buildVideoPesHeader(pts90k)
        val pesPayload = ByteArray(pesHeader.size + esBytes.size)
        System.arraycopy(pesHeader, 0, pesPayload, 0, pesHeader.size)
        System.arraycopy(esBytes, 0, pesPayload, pesHeader.size, esBytes.size)

        // Packetize PES into 188-byte TS packets
        var offset = 0
        var firstPacket = true
        val packet = ByteArray(TS_PACKET_SIZE)

        while (offset < pesPayload.size) {
            val remaining = pesPayload.size - offset
            packet.fill(0xFF.toByte())

            packet[0] = 0x47
            val pusiBit = if (firstPacket) 0x40 else 0x00
            packet[1] = (pusiBit or ((PID_VIDEO shr 8) and 0x1F)).toByte()
            packet[2] = (PID_VIDEO and 0xFF).toByte()

            if (firstPacket) {
                // First TS packet carries Adaptation Field with 6-byte PCR (min 8 bytes adaptation)
                val maxPayloadWithPcr = 184 - 8 // 176 bytes
                val take = remaining.coerceAtMost(maxPayloadWithPcr)
                val adaptationTotalLen = 184 - take // >= 8

                packet[3] = (0x30 or (videoCc and 0x0F)).toByte() // AFC = 11 (adaptation + payload)
                videoCc = (videoCc + 1) and 0x0F

                packet[4] = (adaptationTotalLen - 1).toByte()
                // Flags: random_access_indicator (0x40) on keyframe + PCR_flag (0x10)
                packet[5] = (if (isKeyFrame) 0x50 else 0x10).toByte()
                writePcr(packet, 6, pcrBase)
                // Any extra bytes between index 12 and (4 + adaptationTotalLen) are already 0xFF

                val payloadStart = 4 + adaptationTotalLen
                System.arraycopy(pesPayload, offset, packet, payloadStart, take)
                offset += take
                firstPacket = false
            } else if (remaining >= 184) {
                // Full payload packet (AFC = 01)
                packet[3] = (0x10 or (videoCc and 0x0F)).toByte()
                videoCc = (videoCc + 1) and 0x0F
                System.arraycopy(pesPayload, offset, packet, 4, 184)
                offset += 184
            } else {
                // Final partial packet with stuffing adaptation field (AFC = 11)
                val adaptationTotalLen = 184 - remaining // 1..183
                packet[3] = (0x30 or (videoCc and 0x0F)).toByte()
                videoCc = (videoCc + 1) and 0x0F

                packet[4] = (adaptationTotalLen - 1).toByte()
                if (adaptationTotalLen >= 2) {
                    packet[5] = 0x00 // adaptation flags = 0, rest already 0xFF stuffing
                }
                val payloadStart = 4 + adaptationTotalLen
                System.arraycopy(pesPayload, offset, packet, payloadStart, remaining)
                offset += remaining
            }

            out.write(packet)
        }

        return out.toByteArray()
    }

    @Synchronized
    fun buildPatAndPmtHeader(): ByteArray {
        val out = ByteArray(TS_PACKET_SIZE * 2)
        val pat = buildPatPacket()
        val pmt = buildPmtPacket()
        System.arraycopy(pat, 0, out, 0, TS_PACKET_SIZE)
        System.arraycopy(pmt, 0, out, TS_PACKET_SIZE, TS_PACKET_SIZE)
        return out
    }

    private fun buildPatPacket(): ByteArray {
        val pkt = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((PID_PAT shr 8) and 0x1F)).toByte()
        pkt[2] = (PID_PAT and 0xFF).toByte()
        pkt[3] = (0x10 or (patCc and 0x0F)).toByte()
        patCc = (patCc + 1) and 0x0F

        pkt[4] = 0x00 // pointer_field

        val section = byteArrayOf(
            0x00,                   // table_id = PAT
            0xB0.toByte(), 0x0D,    // section_syntax_indicator=1, length=13
            0x00, 0x01,             // transport_stream_id = 1
            0xC1.toByte(),          // version=0, current_next=1
            0x00,                   // section_number = 0
            0x00,                   // last_section_number = 0
            0x00, 0x01,             // program_number = 1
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

    private fun buildPmtPacket(): ByteArray {
        val pkt = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((PID_PMT shr 8) and 0x1F)).toByte()
        pkt[2] = (PID_PMT and 0xFF).toByte()
        pkt[3] = (0x10 or (pmtCc and 0x0F)).toByte()
        pmtCc = (pmtCc + 1) and 0x0F

        pkt[4] = 0x00 // pointer_field

        val section = byteArrayOf(
            0x02,                   // table_id = PMT
            0xB0.toByte(), 0x12,    // section_syntax_indicator=1, length=18
            0x00, 0x01,             // program_number = 1
            0xC1.toByte(),          // version=0, current_next=1
            0x00,                   // section_number = 0
            0x00,                   // last_section_number = 0
            (0xE0 or ((PID_VIDEO shr 8) and 0x1F)).toByte(),
            (PID_VIDEO and 0xFF).toByte(), // PCR_PID = 0x0100
            0xF0.toByte(), 0x00,    // program_info_length = 0
            0x1B,                   // stream_type = 0x1B (AVC / H.264)
            (0xE0 or ((PID_VIDEO shr 8) and 0x1F)).toByte(),
            (PID_VIDEO and 0xFF).toByte(), // elementary_PID = 0x0100
            0xF0.toByte(), 0x00     // ES_info_length = 0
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

    private fun buildVideoPesHeader(pts90k: Long): ByteArray {
        val header = ByteArray(14)
        header[0] = 0x00
        header[1] = 0x00
        header[2] = 0x01
        header[3] = 0xE0.toByte() // Video stream 0
        header[4] = 0x00          // PES length = 0 (unbounded)
        header[5] = 0x00
        header[6] = 0x84.toByte() // '10' + data_alignment_indicator = 1
        header[7] = 0x80.toByte() // PTS_DTS_flags = '10' (PTS present)
        header[8] = 0x05          // PES_header_data_length = 5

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
        buf[offset + 4] = ((((base and 0x01L) shl 7) or 0x7EL)).toByte() // 6 reserved '1' bits + ext bit 0
        buf[offset + 5] = 0x00 // PCR_ext = 0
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
        var crc = -1 // 0xFFFFFFFF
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
