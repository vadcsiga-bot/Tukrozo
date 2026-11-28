package hu.tvtukor

import java.io.ByteArrayOutputStream

/**
 * Egyszerű MPEG-TS író: H.264 videó (+ opcionális AAC hang ADTS-ben).
 * A sink minden elkészült darabot megkap; a boolean jelzi, hogy kulcskockával kezdődik-e
 * (ott PAT/PMT is van, onnan lehet csatlakozni).
 */
class TsMuxer(
    private val hasAudio: Boolean,
    private val baseUs: Long,
    private val sink: (ByteArray, Boolean) -> Unit
) {
    private companion object {
        const val PMT_PID = 0x1000
        const val VIDEO_PID = 0x100
        const val AUDIO_PID = 0x101
        const val DELAY_90K = 18000L // 0,2 mp dekódolási tartalék
        val AUD = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())
    }

    private val cc = IntArray(0x2000)

    private fun nextCc(pid: Int): Int {
        val v = cc[pid]
        cc[pid] = (v + 1) and 0xF
        return v
    }

    private fun toTicks(us: Long): Long {
        val rel = if (us > baseUs) us - baseUs else 0L
        return (rel * 9 / 100) and 0x1FFFFFFFFL
    }

    private fun crc32(data: ByteArray): Int {
        var crc = -1
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            for (i in 0 until 8) {
                crc = if ((crc and Int.MIN_VALUE) != 0) (crc shl 1) xor 0x04C11DB7 else (crc shl 1)
            }
        }
        return crc
    }

    private fun withCrc(section: ByteArray): ByteArray {
        val c = crc32(section)
        val out = ByteArrayOutputStream()
        out.write(section)
        out.write((c shr 24) and 0xFF)
        out.write((c shr 16) and 0xFF)
        out.write((c shr 8) and 0xFF)
        out.write(c and 0xFF)
        return out.toByteArray()
    }

    private fun patSection(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(0x00)
        b.write(0xB0); b.write(0x0D)
        b.write(0x00); b.write(0x01)
        b.write(0xC1); b.write(0x00); b.write(0x00)
        b.write(0x00); b.write(0x01)
        b.write(0xE0 or (PMT_PID shr 8)); b.write(PMT_PID and 0xFF)
        return withCrc(b.toByteArray())
    }

    private fun pmtSection(): ByteArray {
        val n = if (hasAudio) 2 else 1
        val sectionLen = 9 + 5 * n + 4
        val b = ByteArrayOutputStream()
        b.write(0x02)
        b.write(0xB0 or ((sectionLen shr 8) and 0x0F)); b.write(sectionLen and 0xFF)
        b.write(0x00); b.write(0x01)
        b.write(0xC1); b.write(0x00); b.write(0x00)
        b.write(0xE0 or (VIDEO_PID shr 8)); b.write(VIDEO_PID and 0xFF)
        b.write(0xF0); b.write(0x00)
        b.write(0x1B); b.write(0xE0 or (VIDEO_PID shr 8)); b.write(VIDEO_PID and 0xFF); b.write(0xF0); b.write(0x00)
        if (hasAudio) {
            b.write(0x0F); b.write(0xE0 or (AUDIO_PID shr 8)); b.write(AUDIO_PID and 0xFF); b.write(0xF0); b.write(0x00)
        }
        return withCrc(b.toByteArray())
    }

    private fun psiPacket(pid: Int, section: ByteArray): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((pid shr 8) and 0x1F)).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x10 or nextCc(pid)).toByte()
        pkt[4] = 0
        System.arraycopy(section, 0, pkt, 5, section.size)
        return pkt
    }

    private fun pesPacket(streamId: Int, pts: Long, payload: ByteArray, bounded: Boolean): ByteArray {
        val h = ByteArray(14)
        h[0] = 0; h[1] = 0; h[2] = 1; h[3] = streamId.toByte()
        val len = if (bounded) 8 + payload.size else 0
        h[4] = (len shr 8).toByte()
        h[5] = (len and 0xFF).toByte()
        h[6] = 0x80.toByte()
        h[7] = 0x80.toByte()
        h[8] = 5
        h[9] = (0x21 or ((pts shr 29).toInt() and 0x0E)).toByte()
        h[10] = ((pts shr 22).toInt() and 0xFF).toByte()
        h[11] = (((pts shr 14).toInt() and 0xFE) or 1).toByte()
        h[12] = ((pts shr 7).toInt() and 0xFF).toByte()
        h[13] = (((pts shl 1).toInt() and 0xFE) or 1).toByte()
        return h + payload
    }

    private fun packetize(out: ByteArrayOutputStream, pid: Int, data: ByteArray, pcr: Long?, randomAccess: Boolean) {
        var off = 0
        var first = true
        while (off < data.size) {
            val pkt = ByteArray(188)
            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0) or ((pid shr 8) and 0x1F)).toByte()
            pkt[2] = (pid and 0xFF).toByte()

            var afContent: ByteArray? = null
            if (first && pcr != null) {
                val c = ByteArray(7)
                c[0] = (0x10 or (if (randomAccess) 0x40 else 0)).toByte()
                c[1] = (pcr shr 25).toByte()
                c[2] = (pcr shr 17).toByte()
                c[3] = (pcr shr 9).toByte()
                c[4] = (pcr shr 1).toByte()
                c[5] = ((((pcr and 1L).toInt()) shl 7) or 0x7E).toByte()
                c[6] = 0
                afContent = c
            }
            val afIfPresent = if (afContent != null) 1 + afContent.size else 0
            val capacity = 184 - afIfPresent
            val remaining = data.size - off
            val n: Int
            val afTotal: Int
            if (remaining >= capacity) {
                n = capacity
                afTotal = afIfPresent
            } else {
                n = remaining
                afTotal = 184 - remaining
            }
            val cnt = nextCc(pid)
            if (afTotal > 0) {
                pkt[3] = (0x30 or cnt).toByte()
                pkt[4] = (afTotal - 1).toByte()
                if (afTotal > 1) {
                    var p: Int
                    if (afContent != null) {
                        System.arraycopy(afContent, 0, pkt, 5, afContent.size)
                        p = 5 + afContent.size
                    } else {
                        pkt[5] = 0
                        p = 6
                    }
                    while (p < 4 + afTotal) {
                        pkt[p] = 0xFF.toByte()
                        p++
                    }
                }
            } else {
                pkt[3] = (0x10 or cnt).toByte()
            }
            System.arraycopy(data, off, pkt, 4 + afTotal, n)
            out.write(pkt)
            off += n
            first = false
        }
    }

    private fun firstNalType(d: ByteArray): Int {
        var i = 0
        while (i + 3 < d.size && i < 8) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0) {
                if (d[i + 2].toInt() == 1) return d[i + 3].toInt() and 0x1F
                if (d[i + 2].toInt() == 0 && i + 4 < d.size && d[i + 3].toInt() == 1) return d[i + 4].toInt() and 0x1F
            }
            i++
        }
        return -1
    }

    @Synchronized
    fun writeVideo(frame: ByteArray, ptsUs: Long, key: Boolean, config: ByteArray?) {
        val pcr = toTicks(ptsUs)
        val pts = (pcr + DELAY_90K) and 0x1FFFFFFFFL
        val payload = ByteArrayOutputStream(frame.size + 128)
        payload.write(AUD)
        if (key && config != null && firstNalType(frame) != 7) payload.write(config)
        payload.write(frame)
        val pes = pesPacket(0xE0, pts, payload.toByteArray(), false)
        val out = ByteArrayOutputStream(pes.size + 512)
        if (key) {
            out.write(psiPacket(0, patSection()))
            out.write(psiPacket(PMT_PID, pmtSection()))
        }
        packetize(out, VIDEO_PID, pes, pcr, key)
        sink(out.toByteArray(), key)
    }

    @Synchronized
    fun writeAudio(aac: ByteArray, ptsUs: Long) {
        val frameLen = aac.size + 7
        val adts = ByteArray(frameLen)
        adts[0] = 0xFF.toByte()
        adts[1] = 0xF1.toByte()
        adts[2] = 0x50.toByte() // AAC-LC, 44100 Hz
        adts[3] = (0x80 or ((frameLen shr 11) and 0x03)).toByte() // 2 csatorna
        adts[4] = ((frameLen shr 3) and 0xFF).toByte()
        adts[5] = (((frameLen and 7) shl 5) or 0x1F).toByte()
        adts[6] = 0xFC.toByte()
        System.arraycopy(aac, 0, adts, 7, aac.size)
        val pts = (toTicks(ptsUs) + DELAY_90K) and 0x1FFFFFFFFL
        val pes = pesPacket(0xC0, pts, adts, true)
        val out = ByteArrayOutputStream(pes.size + 256)
        packetize(out, AUDIO_PID, pes, null, false)
        sink(out.toByteArray(), false)
    }
}
