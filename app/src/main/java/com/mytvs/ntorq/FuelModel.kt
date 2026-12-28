package com.mytvs.ntorq

import kotlin.math.max
import kotlin.math.min

/**
 * Live fuel use estimate for the Ntorq 150 (pure Kotlin, unit-tested).
 *
 * The ECU reports no air-flow or fuel-rate PID, so fuel is estimated by
 * "speed-density": the air mass the engine breathes follows from intake pressure (MAP),
 * intake air temperature, RPM and displacement; petrol is ~1/14.7 of that air
 * (corrected by the ECU's short-term fuel trim). A calibration factor, learned from
 * real full-tank fill-ups, absorbs the unknown volumetric efficiency.
 */
object FuelModel {
    const val DISPLACEMENT_M3 = 149.7e-6       // Ntorq 150: 149.7 cc, single cylinder, 4-stroke
    const val VE_DEFAULT = 0.80                 // volumetric efficiency guess (calibrated away)
    const val STOICH = 14.7
    const val PETROL_KG_PER_L = 0.745
    private const val R_AIR = 287.05

    /** Estimated fuel flow in litres/hour (before calibration). */
    fun rawLitresPerHour(mapKpa: Double, iatC: Double, rpm: Double, stftPct: Double = 0.0): Double {
        if (rpm < 300 || mapKpa <= 0) return 0.0
        val airKgS = (mapKpa * 1000 * DISPLACEMENT_M3 * VE_DEFAULT * (rpm / 120.0)) / (R_AIR * (iatC + 273.15))
        val trim = 1 + max(-25.0, min(25.0, stftPct)) / 100
        val fuelKgS = airKgS / STOICH * trim
        return fuelKgS / PETROL_KG_PER_L * 3600
    }

    /** km per litre at this moment; null when stopped (show L/h instead). */
    fun kmPerLitre(speedKmh: Double, litresPerHour: Double): Double? =
        if (speedKmh < 3 || litresPerHour <= 0.01) null else min(150.0, speedKmh / litresPerHour)

    /**
     * New calibration factor after a full-tank fill-up.
     * [actualL] litres it took to refill, [estimatedRawL] uncalibrated estimate of fuel used
     * since the previous full fill-up, [coverage] share of that distance the adapter saw.
     * Returns null when the data isn't good enough to learn from.
     */
    fun recalibrate(old: Double, samples: Int, actualL: Double, estimatedRawL: Double, coverage: Double): Double? {
        if (actualL < 1.0 || estimatedRawL < 0.5 || coverage < 0.85) return null
        val fresh = (actualL / estimatedRawL).coerceIn(0.4, 2.5)
        return if (samples == 0) fresh else (0.6 * old + 0.4 * fresh)
    }
}

/** Accumulates a ride (or the distance since the last full fill-up) from 1 Hz-ish samples. */
class FuelAccumulator {
    var distanceKm = 0.0; private set
    var rawLitres = 0.0; private set
    var seconds = 0.0; private set

    fun add(dtS: Double, speedKmh: Double, rawLph: Double) {
        if (dtS <= 0 || dtS > 5) return          // ignore gaps (reconnects)
        distanceKm += speedKmh * dtS / 3600
        rawLitres += rawLph * dtS / 3600
        seconds += dtS
    }

    fun reset() { distanceKm = 0.0; rawLitres = 0.0; seconds = 0.0 }

    fun restore(km: Double, l: Double, s: Double) { distanceKm = km; rawLitres = l; seconds = s }

    fun avgKmPerLitre(calibration: Double): Double? {
        val l = rawLitres * calibration
        return if (distanceKm < 0.5 || l < 0.01) null else distanceKm / l
    }
}
