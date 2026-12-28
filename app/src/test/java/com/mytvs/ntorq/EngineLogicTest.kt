package com.mytvs.ntorq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineLogicTest {
    @Test fun idleFuelFlowPlausible() {
        // Values read from the user's Ntorq at idle: MAP 40 kPa, IAT 33 °C, 1723 rpm, STFT -9 %.
        val lph = FuelModel.rawLitresPerHour(40.0, 33.0, 1723.0, -9.4)
        assertTrue("idle $lph L/h", lph in 0.1..0.4)
        assertNull(FuelModel.kmPerLitre(0.0, lph))
    }

    @Test fun cruiseMileagePlausible() {
        val lph = FuelModel.rawLitresPerHour(70.0, 30.0, 6000.0, 0.0)
        val kmpl = FuelModel.kmPerLitre(50.0, lph)!!
        assertTrue("cruise $kmpl km/l", kmpl in 20.0..70.0)
    }

    @Test fun engineOffIsZero() {
        assertEquals(0.0, FuelModel.rawLitresPerHour(101.0, 30.0, 0.0), 0.0)
    }

    @Test fun calibration() {
        assertEquals(1.2, FuelModel.recalibrate(1.0, 0, 6.0, 5.0, 0.95)!!, 1e-9)
        assertEquals(0.6 * 1.2 + 0.4 * 1.0, FuelModel.recalibrate(1.2, 1, 5.0, 5.0, 0.9)!!, 1e-9)
        assertNull(FuelModel.recalibrate(1.0, 0, 6.0, 5.0, 0.5))      // adapter missed half the riding
        assertNull(FuelModel.recalibrate(1.0, 0, 0.5, 5.0, 1.0))      // tiny top-up
    }

    @Test fun accumulator() {
        val a = FuelAccumulator()
        repeat(3600) { a.add(1.0, 36.0, 1.0) }                          // 1 h at 36 km/h, 1 L/h
        assertEquals(36.0, a.distanceKm, 1e-6)
        assertEquals(1.0, a.rawLitres, 1e-6)
        assertEquals(36.0, a.avgKmPerLitre(1.0)!!, 1e-6)
        a.add(30.0, 36.0, 1.0)                                          // reconnect gap ignored
        assertEquals(36.0, a.distanceKm, 1e-6)
    }

    @Test fun reminderStatus() {
        val r = Reminder(1, "Oil", 100, 6000, 6, 3000)
        assertEquals(GarageMath.Due.OK, GarageMath.status(r, 80, 5000))
        assertEquals(GarageMath.Due.SOON, GarageMath.status(r, 95, 5000))
        assertEquals(GarageMath.Due.SOON, GarageMath.status(r, 80, 5850))
        assertEquals(GarageMath.Due.OVERDUE, GarageMath.status(r, 101, 5000))
        assertEquals(GarageMath.Due.OVERDUE, GarageMath.status(r, 80, 6001))
        assertEquals(GarageMath.Due.OK, GarageMath.status(Reminder(2, "PUC", null, null, 12, null), 80, null))
    }

    @Test fun reminderNext() {
        val n = GarageMath.next(Reminder(1, "Oil", 100, 6000, 6, 3000), 120, 5600)!!
        assertEquals(120 + 183L, n.dueEpochDay)
        assertEquals(8600, n.dueKm)
        assertNull(GarageMath.next(Reminder(3, "One-off", 100, null, null, null), 120, 5600))
    }

    @Test fun realMileageFromFillUps() {
        val f = listOf(
            FillUp(1, 1, 5.0, 500.0, 1000, true),
            FillUp(2, 5, 2.0, 200.0, 1100, false),
            FillUp(3, 9, 4.0, 400.0, 1240, true),     // 240 km on 6 L → 40 km/l
            FillUp(4, 12, 3.0, 300.0, 1360, true),    // 120 km on 3 L → 40 km/l
        )
        val m = GarageMath.fillUpMileage(f)
        assertEquals(2, m.size)
        assertEquals(40.0, m[0], 1e-9)
        assertEquals(40.0, m[1], 1e-9)
    }

    @Test fun multiPidSingleAndMultiFrame() {
        // ATS0 single frame: 41 0C 1AF8 0D 00 11 19
        val m = ObdProtocol.multiPid("410C1AF80D001119\r\r", listOf(0x0C, 0x0D, 0x11))
        assertEquals(listOf(0x1A, 0xF8), m[0x0C]); assertEquals(listOf(0x00), m[0x0D]); assertEquals(listOf(0x19), m[0x11])
        // CAN multi-frame answer for 6 PIDs
        val raw = "00C\r0:410C1AF80D00\r1:11190B280F4906\r2:74000000000000\r"
        val m2 = ObdProtocol.multiPid(raw, listOf(0x0C, 0x0D, 0x11, 0x0B, 0x0F, 0x06))
        assertEquals(6, m2.size)
        assertEquals(listOf(0x74), m2[0x06])
        assertTrue(ObdProtocol.multiPid("NO DATA\r", listOf(0x0C)).isEmpty())
    }

    @Test fun readinessFromUsersScooter() {
        // 0101 → 00 07 61 00 from the OBD test
        val r = ObdProtocol.readiness(listOf(0x00, 0x07, 0x61, 0x00)).toMap()
        assertEquals(setOf("Misfire", "Fuel system", "Components", "Catalyst", "O2 sensor", "O2 sensor heater"), r.keys)
        assertTrue(r.values.all { it })
        val r2 = ObdProtocol.readiness(listOf(0x00, 0x07, 0x61, 0x01)).toMap()
        assertEquals(false, r2["Catalyst"])
    }

    @Test fun dtcExplanations() {
        val e = DtcInfo.explain("p0171")
        assertEquals("P0171", e.code); assertTrue(e.specific); assertEquals(DtcInfo.Severity.MEDIUM, e.severity)
        val g = DtcInfo.explain("P1234")
        assertTrue(!g.specific && g.title.contains("TVS-specific"))
        assertNotNull(DtcInfo.explain("U0100").title)
        assertEquals(DtcInfo.Severity.HIGH, DtcInfo.explain("P0301").severity)
    }
}
