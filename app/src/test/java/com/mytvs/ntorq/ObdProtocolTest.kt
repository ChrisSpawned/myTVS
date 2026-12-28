package com.mytvs.ntorq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdProtocolTest {
    @Test fun readOnlyWhitelist() {
        assertTrue(ObdProtocol.isAllowed("010C"))
        assertTrue(ObdProtocol.isAllowed("03"))
        assertTrue(ObdProtocol.isAllowed("0902"))
        assertTrue(ObdProtocol.isAllowed("ATSP5"))
        assertFalse(ObdProtocol.isAllowed("04"))          // clear codes: never
        assertFalse(ObdProtocol.isAllowed("2E F1 90"))    // write data by id
        assertFalse(ObdProtocol.isAllowed("31 01"))       // routine control
        assertFalse(ObdProtocol.isAllowed("10 03"))       // session control
    }

    @Test fun rpmWithEchoAndSearching() {
        val raw = "010C\rSEARCHING...\r41 0C 1A F8 \r\r>"
        val d = ObdProtocol.pidData(raw, 1, 0x0C)!!
        assertEquals(1726.0, ObdProtocol.PIDS[0x0C]!!.decode(d)!!, 0.01)   // (0x1A*256+0xF8)/4
    }

    @Test fun compactNoSpaces() {
        assertEquals(listOf(0x41, 0x05, 0x7B), ObdProtocol.bytes("41057B"))
        assertEquals(83.0, ObdProtocol.PIDS[0x05]!!.decode(ObdProtocol.pidData("41057B", 1, 5)!!)!!, 0.01)
    }

    @Test fun supportedBitmap() {
        // 0100 → BE 3E B8 11: classic example
        val s = ObdProtocol.supported(0, listOf(0xBE, 0x3E, 0xB8, 0x11))
        assertTrue(0x01 in s && 0x0C in s && 0x0D in s && 0x20 in s)
        assertFalse(0x02 in s)
    }

    @Test fun errorsDetected() {
        assertTrue(ObdProtocol.isError("SEARCHING...\rUNABLE TO CONNECT\r>"))
        assertTrue(ObdProtocol.isError("NO DATA\r>"))
        assertTrue(ObdProtocol.isError("BUS INIT: ...ERROR\r>"))
        assertFalse(ObdProtocol.isError("41 00 BE 3E B8 11\r>"))
    }

    @Test fun dtcsCanAndKline() {
        assertEquals(listOf("P0123", "P0456"), ObdProtocol.dtcs("43 02 01 23 04 56\r>", 3))         // CAN, count byte
        assertEquals(listOf("P0123", "C0300"), ObdProtocol.dtcs("43 01 23 43 00 00 00\r>", 3))      // K-line, 3 slots
        assertEquals(emptyList<String>(), ObdProtocol.dtcs("43 00\r>", 3))
        assertEquals(listOf("U0100"), ObdProtocol.dtcs("47 01 C1 00\r>", 7))
        assertEquals("B1234", ObdProtocol.dtc(0x92, 0x34))
    }

    @Test fun vinCanMultiFrame() {
        val raw = "014\r0: 49 02 01 4D 44 33\r1: 34 47 46 32 31 47 35\r2: 4B 31 32 33 34 35 36\r>"
        assertEquals("MD34GF21G5K123456", ObdProtocol.vin(raw))
    }

    @Test fun vinKline() {
        val raw = "49 02 01 00 00 00 4D\r49 02 02 44 33 34 47\r49 02 03 46 32 31 47\r49 02 04 35 4B 31 32\r49 02 05 33 34 35 36\r>"
        assertEquals("MD34GF21G5K123456", ObdProtocol.vin(raw))
    }

    @Test fun milStatus() {
        assertEquals(true to 2, ObdProtocol.milStatus(listOf(0x82, 0x07, 0x65, 0x00)))
        assertNull(ObdProtocol.milStatus(null))
    }

    @Test fun multiPidGroupsFitOneCanFrame() {
        val g = ObdProtocol.singleFrameGroups(listOf(0x0C, 0x0D, 0x11, 0x0B, 0x0F, 0x06))
        assertEquals(listOf(listOf(0x0C, 0x0D), listOf(0x11, 0x0B, 0x0F), listOf(0x06)), g)
        for (grp in g) assertTrue(1 + grp.sumOf { 1 + ObdProtocol.PID_LEN[it]!! } <= 7)
    }
}
