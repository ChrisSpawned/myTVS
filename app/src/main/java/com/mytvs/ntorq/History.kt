package com.mytvs.ntorq

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One ride, recorded automatically from engine data while the adapter was connected. */
data class Trip(
    val startMs: Long, val endMs: Long,
    val km: Double, val rawLitres: Double, val movingS: Double, val idleS: Double,
    val maxSpeed: Double, val maxRpm: Double, val maxOilC: Double?,
    val restingVolt: Double?, val minRunVolt: Double?, val maxRunVolt: Double?,
    val odoStart: Double?, val odoEnd: Double?,
) {
    val durationS get() = (endMs - startMs) / 1000.0
    fun kmPerLitre(): Double? = if (km < 0.5 || rawLitres < 0.01) null else km / rawLitres
    fun avgMovingKmh(): Double? = if (movingS < 30) null else km / (movingS / 3600)
}

/** A fault code seen on the scooter, with when it was first and last seen. */
data class FaultEvent(val code: String, val firstMs: Long, val lastMs: Long, val pending: Boolean)

/** Builds a Trip from samples (pure, unit-tested). */
class TripBuilder(val startMs: Long, val odoStart: Double?, restingVolt: Double? = null) {
    var km = 0.0; private set
    var rawLitres = 0.0; private set
    private var movingS = 0.0; private var idleS = 0.0
    private var maxSpeed = 0.0; private var maxRpm = 0.0; private var maxOil: Double? = null
    private var resting: Double? = restingVolt; private var minRun: Double? = null; private var maxRun: Double? = null
    var lastEngineOnMs = startMs; private set

    fun add(nowMs: Long, dtS: Double, speed: Double, rpm: Double, rawLph: Double, oilC: Double?, volt: Double?) {
        if (volt != null) {
            if (rpm < 300) { if (resting == null) resting = volt }          // battery before the engine runs
            else { minRun = minOf(minRun ?: volt, volt); maxRun = maxOf(maxRun ?: volt, volt) }
        }
        if (rpm >= 300) lastEngineOnMs = nowMs
        if (oilC != null) maxOil = maxOf(maxOil ?: oilC, oilC)
        if (dtS <= 0 || dtS > 5) return
        km += speed * dtS / 3600
        rawLitres += rawLph * dtS / 3600
        if (speed >= 3) movingS += dtS else if (rpm >= 300) idleS += dtS
        maxSpeed = maxOf(maxSpeed, speed); maxRpm = maxOf(maxRpm, rpm)
    }

    fun build(endMs: Long, odoEnd: Double?) = Trip(startMs, endMs, km, rawLitres, movingS, idleS, maxSpeed, maxRpm, maxOil,
        resting, minRun, maxRun, odoStart, odoEnd)

    /** Worth keeping? (ignore a few seconds of ignition-on in the garage) */
    fun meaningful() = km >= 0.2 || movingS + idleS >= 120
}

/** Summary numbers over many trips (pure, unit-tested). */
object HistoryMath {
    data class Summary(val trips: Int, val km: Double, val hours: Double, val kmPerLitre: Double?, val maxSpeed: Double,
                       val maxOil: Double?, val avgResting: Double?, val minResting: Double?, val minRun: Double?, val maxRun: Double?)

    fun summary(t: List<Trip>): Summary {
        val km = t.sumOf { it.km }; val l = t.sumOf { it.rawLitres }
        val rest = t.mapNotNull { it.restingVolt }
        return Summary(t.size, km, t.sumOf { it.durationS } / 3600, if (km >= 1 && l > 0.02) km / l else null,
            t.maxOfOrNull { it.maxSpeed } ?: 0.0, t.mapNotNull { it.maxOilC }.maxOrNull(),
            rest.takeIf { it.isNotEmpty() }?.average(), rest.minOrNull(),
            t.mapNotNull { it.minRunVolt }.minOrNull(), t.mapNotNull { it.maxRunVolt }.maxOrNull())
    }

    /** Plain-language battery verdict from resting (engine off) and charging (running) voltage. */
    fun batteryNote(s: Summary): String? {
        val r = s.minResting; val hi = s.maxRun; val lo = s.minRun
        val parts = ArrayList<String>()
        if (r != null) parts.add(when {
            r >= 12.4 -> "Battery healthy (%.1f V before starting)".format(r)
            r >= 12.0 -> "Battery a little low (%.1f V before starting) — fine if it starts easily".format(r)
            else -> "Battery weak (%.1f V before starting) — get it tested".format(r)
        })
        if (hi != null && hi > 15.0) parts.add("Charging voltage high (%.1f V) — have the regulator checked".format(hi))
        else if (lo != null && lo < 12.8) parts.add("Charging voltage dipped to %.1f V while running".format(lo))
        else if (hi != null) parts.add("Charging normal (%.1f–%.1f V while running)".format(lo ?: hi, hi))
        return parts.joinToString(". ").ifBlank { null }
    }
}

/** Automatic, persistent history: trips, fault codes seen, odometer. */
object History {
    private const val PREFS = "history"
    private lateinit var app: Context
    var trips: List<Trip> = emptyList(); private set
    var faults: List<FaultEvent> = emptyList(); private set
    @Volatile var odoKm: Double? = null; private set
    private var odoTenths = -1

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        trips = arr(p.getString("trips", "[]")).mapNotNull { o -> runCatching { tripFrom(o) }.getOrNull() }
        faults = arr(p.getString("faults", "[]")).map { FaultEvent(it.getString("c"), it.getLong("f"), it.getLong("l"), it.optBoolean("p")) }
        odoTenths = p.getInt("odo10", -1)          // "odo" (v0.27.0) wrongly held tenths as km
        odoKm = odoTenths.takeIf { it > 0 }?.let { it / 10.0 }
    }

    private fun arr(s: String?): List<JSONObject> = try {
        val a = JSONArray(s ?: "[]"); (0 until a.length()).map { a.getJSONObject(it) }
    } catch (_: Exception) { emptyList() }

    private fun d(o: JSONObject, k: String): Double? = if (o.has(k) && !o.isNull(k)) o.getDouble(k) else null

    private fun tripFrom(o: JSONObject) = Trip(o.getLong("s"), o.getLong("e"), o.getDouble("km"), o.getDouble("l"),
        o.getDouble("mv"), o.getDouble("id"), o.getDouble("vs"), o.getDouble("vr"), d(o, "oil"),
        d(o, "vrest"), d(o, "vmin"), d(o, "vmax"), d(o, "o1"), d(o, "o2"))

    private fun tripJson(t: Trip) = JSONObject().put("s", t.startMs).put("e", t.endMs).put("km", t.km).put("l", t.rawLitres)
        .put("mv", t.movingS).put("id", t.idleS).put("vs", t.maxSpeed).put("vr", t.maxRpm)
        .put("oil", t.maxOilC ?: JSONObject.NULL).put("vrest", t.restingVolt ?: JSONObject.NULL)
        .put("vmin", t.minRunVolt ?: JSONObject.NULL).put("vmax", t.maxRunVolt ?: JSONObject.NULL)
        .put("o1", t.odoStart ?: JSONObject.NULL).put("o2", t.odoEnd ?: JSONObject.NULL)

    @Synchronized
    private fun save() {
        if (!::app.isInitialized) return
        val t = JSONArray(); trips.forEach { t.put(tripJson(it)) }
        val f = JSONArray(); faults.forEach { f.put(JSONObject().put("c", it.code).put("f", it.firstMs).put("l", it.lastMs).put("p", it.pending)) }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("trips", t.toString()).putString("faults", f.toString()).putInt("odo10", odoTenths).apply()
    }

    /** Odometer from the cluster, in tenths of a km (frame 0x10 bytes 2–3). */
    fun onOdometer(tenths: Int) {
        if (tenths <= 0 || tenths == odoTenths) return
        odoTenths = tenths
        odoKm = tenths / 10.0
        if (::app.isInitialized && tenths % 10 == 0) save()
    }

    @Synchronized
    fun addTrip(t: Trip) {
        trips = (trips + t).takeLast(500)
        save()
        FrameLog.add("TRIP", "saved: %.1f km, %.0f min, max %.0f km/h".format(t.km, t.durationS / 60, t.maxSpeed))
    }

    @Synchronized
    fun onCodes(stored: List<String>, pending: List<String>) {
        val now = System.currentTimeMillis()
        var changed = false
        val list = faults.toMutableList()
        for ((code, isPending) in stored.map { it to false } + pending.filter { it !in stored }.map { it to true }) {
            val i = list.indexOfFirst { it.code == code }
            if (i < 0) { list.add(FaultEvent(code, now, now, isPending)); changed = true }
            else { list[i] = list[i].copy(lastMs = now, pending = isPending && list[i].pending); changed = true }
        }
        if (changed) { faults = list.takeLast(100); save() }
    }
}
