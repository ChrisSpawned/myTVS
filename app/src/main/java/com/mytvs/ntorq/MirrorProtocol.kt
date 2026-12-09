package com.mytvs.ntorq

/**
 * Byte-level recipe of TVS's Wi-Fi map mirroring (com.tvs.screen_mirroring), reproduced
 * from the official app so the cluster sees exactly what it would see from it.
 * Pure Kotlin — unit-tested on CI.
 *
 *  - Control: every second a TCP "rolling" packet to 192.168.1.1:2000 (a new connection
 *    per packet). Its navigation-status signal 0xAA asks the cluster to show the
 *    mirrored map, 0x55 to stop.
 *  - Cluster → phone: 22-byte messages to a TCP server the phone runs on port 4444.
 *  - Video: H.264 split into 1024-byte chunks, each sent as UDP to 192.168.1.1:5000 with
 *    a 12-byte RTP header + a 2-byte FU-A style marker. Acks come back on UDP 5001.
 */
object MirrorProtocol {
    const val CLUSTER_IP = "192.168.1.1"
    const val TCP_PORT_CLUSTER = 2000
    const val TCP_PORT_PHONE = 4444
    const val UDP_PORT_VIDEO = 5000
    const val UDP_PORT_ACK = 5001
    const val NAV_MIRROR_ON: Byte = 0xAA.toByte()
    const val NAV_MIRROR_OFF: Byte = 0x55
    private const val SSRC = 100065L

    /** Wi-Fi password the cluster sends in BLE frame 0x29: the 16 decoded data bytes as ASCII. */
    fun wifiPassword(frame29Payload: ByteArray): String =
        String(CharArray(16) { (frame29Payload[it].toInt() and 0xFF).toChar() })

    /**
     * One rolling (heartbeat) packet:
     * 5A 5A | len(2) | signals(2) | checksum | counter(2) | 00 00 | data | 5B 5B
     * data = 02 01 00 05 · 54 56 53 rollHi rollLo · [05 07 00 01 navStatus]
     * checksum = sum(data) & 0xFF; len = whole packet length.
     */
    fun rollingPacket(rollingCounter: Int, packetCounter: Int, navStatus: Byte?): ByteArray {
        val data = ArrayList<Byte>()
        listOf(2, 1, 0, 5, 0x54, 0x56, 0x53).forEach { data.add(it.toByte()) }
        data.add((rollingCounter shr 8 and 0xFF).toByte()); data.add((rollingCounter and 0xFF).toByte())
        if (navStatus != null) { listOf(5, 7, 0, 1).forEach { data.add(it.toByte()) }; data.add(navStatus) }
        val d = data.toByteArray()
        val ck = (d.sumOf { it.toInt() } and 0xFF).toByte()
        val signals = 4   // official: noSignals = 3, then ++ in createRollingData
        val total = 2 + 2 + 2 + 1 + 2 + 2 + d.size + 2
        val out = ArrayList<Byte>(total)
        out.add(0x5A); out.add(0x5A)
        out.add((total shr 8 and 0xFF).toByte()); out.add((total and 0xFF).toByte())
        out.add((signals shr 8 and 0xFF).toByte()); out.add((signals and 0xFF).toByte())
        out.add(ck)
        out.add((packetCounter shr 8 and 0xFF).toByte()); out.add((packetCounter and 0xFF).toByte())
        out.add(0); out.add(0)
        d.forEach { out.add(it) }
        out.add(0x5B); out.add(0x5B)
        return out.toByteArray()
    }

    /** Splits encoder output into frames to send, exactly like H264Parser.processH264NalValues. */
    class Packetizer {
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var seq = 0

        /** Returns the UDP payloads for this encoder output buffer. */
        fun process(s: ByteArray, nowMs: Long): List<ByteArray> {
            val out = ArrayList<ByteArray>()
            var i = 0
            while (i < s.size - 4) {
                if (isStartCode(s, i)) {
                    val b = s[i + 3].toInt()
                    val nal = if (b and 31 == 5) 5 else s[i + 4].toInt() and 31
                    when (nal) {
                        1, 5 -> {
                            val end = nalEnd(s, i)
                            val start = if (nal == 1) i + 5 else i
                            if (start < end) {
                                val frame = s.copyOfRange(start, end)
                                val payload = if (nal == 5) (sps ?: ByteArray(0)) + (pps ?: ByteArray(0)) + frame else frame
                                out.addAll(chunks(payload, nal, nowMs))
                            }
                        }
                        7 -> sps = s.copyOfRange(minOf(i + 5, s.size), nalEnd(s, i))
                        8 -> pps = s.copyOfRange(i, nalEnd(s, i))
                    }
                    i += 3
                } else i++
            }
            return out
        }

        private fun isStartCode(s: ByteArray, i: Int): Boolean =
            (s[i].toInt() == 0 && s[i + 1].toInt() == 0 && s[i + 2].toInt() == 0 && s[i + 3].toInt() == 1) ||
                (s[i].toInt() == 0 && s[i + 1].toInt() == 0 && s[i + 2].toInt() == 1)

        private fun nalEnd(s: ByteArray, startIndex: Int): Int {
            var j = startIndex + 2
            while (j < s.size - 2) {
                val c = s[j + 2].toInt()
                if (s[j].toInt() == 0 && s[j + 1].toInt() == 0 && (c == 1 || c == 0) && j + 3 < s.size && s[j + 3].toInt() != 0) return j
                j++
            }
            return s.size
        }

        private fun chunks(payload: ByteArray, nal: Int, ts: Long): List<ByteArray> {
            val (first, mid, last) = if (nal == 5)
                Triple(byteArrayOf(0x7C, 0x87.toByte()), byteArrayOf(0x7C, 0x07), byteArrayOf(0x7C, 0x47))
            else Triple(byteArrayOf(0x5C, 0x81.toByte()), byteArrayOf(0x5C, 0x01), byteArrayOf(0x5C, 0x41))
            val parts = payload.toList().chunked(1024).map { it.toByteArray() }
            return parts.mapIndexed { idx, c ->
                val marker = if (idx == 0) first else if (idx == parts.lastIndex) last else mid
                val h = ByteArray(12)
                h[0] = 0x80.toByte(); h[1] = 96
                h[2] = (seq shr 8).toByte(); h[3] = seq.toByte()
                h[4] = (ts shr 24).toByte(); h[5] = (ts shr 16).toByte(); h[6] = (ts shr 8).toByte(); h[7] = ts.toByte()
                h[8] = (SSRC shr 24).toByte(); h[9] = (SSRC shr 16).toByte(); h[10] = (SSRC shr 8).toByte(); h[11] = SSRC.toByte()
                seq = (seq + 1) % 65536
                h + marker + c
            }
        }
    }
}
