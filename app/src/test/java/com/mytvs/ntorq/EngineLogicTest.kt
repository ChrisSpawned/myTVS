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

    @Test fun tripRecording() {
        val t = TripBuilder(0, 560.0, restingVolt = 12.7)
        var now = 0L
        repeat(600) { now += 1000; t.add(now, 1.0, 36.0, 4000.0, 1.2, 70.0 + it / 60.0, 13.9) }   // 10 min at 36 km/h
        repeat(60) { now += 1000; t.add(now, 1.0, 0.0, 1700.0, 0.26, 80.0, 13.8) }               // 1 min idle
        val trip = t.build(now, 566.0)
        assertEquals(6.0, trip.km, 1e-6)
        assertEquals(0.2 + 0.26 / 60, trip.rawLitres, 1e-6)
        assertEquals(600.0, trip.movingS, 1e-9); assertEquals(60.0, trip.idleS, 1e-9)
        assertEquals(36.0, trip.avgMovingKmh()!!, 1e-6)
        assertEquals(12.7, trip.restingVolt!!, 1e-9)
        assertEquals(13.8, trip.minRunVolt!!, 1e-9)
        assertEquals(80.0, trip.maxOilC!!, 1e-9)
        assertTrue(t.meaningful())
        assertTrue(trip.kmPerLitre()!! in 28.0..30.0)
    }

    @Test fun tripIgnoresGapsAndShortStops() {
        val t = TripBuilder(0, null)
        t.add(1000, 30.0, 50.0, 5000.0, 2.0, null, null)    // 30 s gap (adapter dropped) not counted
        assertEquals(0.0, t.km, 1e-9)
        t.add(2000, 1.0, 0.0, 1700.0, 0.26, null, 12.6)      // engine running: not a resting voltage
        assertNull(t.build(2000, null).restingVolt)
        assertTrue(!t.meaningful())
    }

    @Test fun historySummaryAndBattery() {
        fun trip(km: Double, l: Double, rest: Double?, lo: Double, hi: Double) =
            Trip(0, 3_600_000, km, l, 3000.0, 600.0, 80.0, 7000.0, 95.0, rest, lo, hi, null, null)
        val s = HistoryMath.summary(listOf(trip(20.0, 0.5, 12.7, 13.6, 14.2), trip(10.0, 0.25, 12.5, 13.5, 14.4)))
        assertEquals(2, s.trips); assertEquals(30.0, s.km, 1e-9); assertEquals(2.0, s.hours, 1e-9)
        assertEquals(40.0, s.kmPerLitre!!, 1e-9)
        assertEquals(12.5, s.minResting!!, 1e-9)
        assertTrue(HistoryMath.batteryNote(s)!!.startsWith("Battery healthy"))
        val weak = HistoryMath.summary(listOf(trip(1.0, 0.03, 11.8, 13.0, 15.4)))
        val note = HistoryMath.batteryNote(weak)!!
        assertTrue(note.contains("weak")); assertTrue(note.contains("regulator"))
        assertNull(HistoryMath.batteryNote(HistoryMath.summary(emptyList())))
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
