package com.mytvs.ntorq

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MirrorProtocolTest {
    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    @Test fun passwordFromFrame29() {
        // Decoded payload bytes are plain ASCII.
        val p = "Abcdefgh12345678".toByteArray()
        assertEquals("Abcdefgh12345678", MirrorProtocol.wifiPassword(p))
    }

    @Test fun rollingPacketWithoutNavStatus() {
        val pkt = MirrorProtocol.rollingPacket(0x0102, 7, null)
        // data = 02 01 00 05 54 56 53 01 02 → sum = 0x108 → ck 0x08
        assertEquals("5A 5A 00 16 00 04 08 00 07 00 00 02 01 00 05 54 56 53 01 02 5B 5B", hex(pkt))
        assertEquals(pkt.size, ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF))
    }

    @Test fun rollingPacketMirrorOn() {
        val pkt = MirrorProtocol.rollingPacket(0, 0, MirrorProtocol.NAV_MIRROR_ON)
        // data = 02 01 00 05 54 56 53 00 00 05 07 00 01 AA
        val data = byteArrayOf(2, 1, 0, 5, 0x54, 0x56, 0x53, 0, 0, 5, 7, 0, 1, 0xAA.toByte())
        assertEquals(13 + data.size, pkt.size)
        assertEquals((data.sumOf { it.toInt() } and 0xFF).toByte(), pkt[6])
        assertArrayEquals(data, pkt.copyOfRange(11, 11 + data.size))
        assertEquals(0x5B.toByte(), pkt.last())
    }

    @Test fun packetizesIdrWithSpsPps() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F, 0x11)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idr = byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(2000) { 0x55 }
        val pk = MirrorProtocol.Packetizer()
        assertEquals(0, pk.process(sps + pps, 1000).size)   // config only
        val pkts = pk.process(idr, 0x11223344)
        // payload = SPS body (no start code / header) + PPS (with start code) + IDR (with start code)
        val payload = byteArrayOf(0x42, 0x00, 0x1F, 0x11) + pps + idr
        assertEquals((payload.size + 1023) / 1024, pkts.size)
        val p0 = pkts[0]
        assertEquals("80 60 00 00 11 22 33 44 00 01 86 E1 7C 87", hex(p0.copyOfRange(0, 14)))
        assertArrayEquals(payload.copyOfRange(0, 1024), p0.copyOfRange(14, p0.size))
        assertEquals("7C 47", hex(pkts.last().copyOfRange(12, 14)))
        assertEquals(1.toByte(), pkts[1][3])   // sequence increments
    }

    @Test fun packetizesPFrameWithoutHeader() {
        val p = byteArrayOf(0, 0, 0, 1, 0x41, 9, 8, 7)
        val pkts = MirrorProtocol.Packetizer().process(p, 5)
        assertEquals(1, pkts.size)
        assertEquals("5C 81 09 08 07", hex(pkts[0].copyOfRange(12, pkts[0].size)))
    }
}
