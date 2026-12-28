package com.mytvs.ntorq

import kotlin.math.max
import kotlin.math.min

/**
 * Live fuel use estimate for the Ntorq 150 (pure Kotlin, unit-tested).
 *
 * The ECU reports no air-flow or fuel-rate PID, so fuel is estimated by
 * "speed-density": the air mass the engine breathes follows from intake pressure (MAP),
 * intake air temperature, RPM and displacement; petrol is ~1/14.7 of that air
 * (corrected by the ECU's short-term fuel trim). Volumetric efficiency is a fixed
 * guess, so treat the result as an estimate (roughly ±15–20 %).
 */
object FuelModel {
    const val DISPLACEMENT_M3 = 149.7e-6       // Ntorq 150: 149.7 cc, single cylinder, 4-stroke
    const val VE_DEFAULT = 0.80                 // volumetric efficiency guess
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
}
