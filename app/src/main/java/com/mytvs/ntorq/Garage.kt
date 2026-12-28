package com.mytvs.ntorq

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One fuel fill-up. [full] = filled to the brim (needed for mileage and calibration). */
data class FillUp(val id: Long, val epochDay: Long, val litres: Double, val amount: Double, val odoKm: Int?, val full: Boolean)

/** Service, repair, toll, wash, parts, insurance… */
data class Expense(val id: Long, val epochDay: Long, val kind: String, val amount: Double, val odoKm: Int?, val note: String)

/**
 * A reminder due on a date and/or at an odometer reading. When marked done it moves
 * forward by its interval (if it has one).
 */
data class Reminder(
    val id: Long, val name: String,
    val dueEpochDay: Long?, val dueKm: Int?,
    val everyMonths: Int?, val everyKm: Int?,
)

/** Pure helpers (unit-tested). */
object GarageMath {
    enum class Due { OVERDUE, SOON, OK }

    fun status(r: Reminder, todayEpochDay: Long, odoKm: Int?): Due {
        val daysLeft = r.dueEpochDay?.let { it - todayEpochDay }
        val kmLeft = if (r.dueKm != null && odoKm != null) r.dueKm - odoKm else null
        if ((daysLeft != null && daysLeft < 0) || (kmLeft != null && kmLeft < 0)) return Due.OVERDUE
        if ((daysLeft != null && daysLeft <= 7) || (kmLeft != null && kmLeft <= 200)) return Due.SOON
        return Due.OK
    }

    /** Next occurrence after being done today at [odoKm]. Null = one-off, remove it. */
    fun next(r: Reminder, todayEpochDay: Long, odoKm: Int?): Reminder? {
        if (r.everyMonths == null && r.everyKm == null) return null
        val day = r.everyMonths?.let { todayEpochDay + Math.round(it * 30.44) }
        val km = r.everyKm?.let { e -> (odoKm ?: r.dueKm?.minus(e))?.plus(e) }
        return r.copy(dueEpochDay = day, dueKm = km)
    }

    /**
     * Real mileage from fill-ups: distance between two full fill-ups ÷ litres added
     * after the first one (partial fills in between count too). Returns km/l per interval,
     * newest last.
     */
    fun fillUpMileage(fills: List<FillUp>): List<Double> {
        val sorted = fills.filter { it.odoKm != null }.sortedWith(compareBy({ it.odoKm }, { it.id }))
        val out = ArrayList<Double>()
        var startOdo: Int? = null
        var litres = 0.0
        for (f in sorted) {
            if (startOdo == null) { if (f.full) startOdo = f.odoKm; continue }
            litres += f.litres
            if (f.full) {
                val km = f.odoKm!! - startOdo
                if (km > 0 && litres > 0.2) out.add(km / litres)
                startOdo = f.odoKm; litres = 0.0
            }
        }
        return out
    }

    fun defaultReminders(odoKm: Int?, todayEpochDay: Long): List<Reminder> {
        val base = odoKm ?: 0
        return listOf(
            Reminder(1, "Engine oil change", todayEpochDay + 183, base + 3000, 6, 3000),
            Reminder(2, "General service", todayEpochDay + 183, base + 3000, 6, 3000),
            Reminder(3, "Insurance renewal", null, null, 12, null),
            Reminder(4, "PUC (pollution certificate)", null, null, 12, null),
        )
    }
}

/** Fill-ups, expenses, reminders and the mileage-calibration state, kept on the phone. */
object Garage {
    private const val PREFS = "garage"
    private lateinit var app: Context

    var fills: List<FillUp> = emptyList(); private set
    var expenses: List<Expense> = emptyList(); private set
    var reminders: List<Reminder> = emptyList(); private set

    /** Mileage calibration learned from fill-ups. */
    var calibration = 1.0; private set
    var calibrationSamples = 0; private set
    /** Fuel model accumulated since the last full fill-up. */
    val sinceFill = FuelAccumulator()
    var sinceFillStartOdo: Int? = null; private set
    var lastOdoKm: Int? = null; private set

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fills = arr(p.getString("fills", "[]")).map {
            FillUp(it.getLong("id"), it.getLong("day"), it.getDouble("l"), it.optDouble("amt", 0.0),
                it.optInt("odo", -1).takeIf { o -> o >= 0 }, it.optBoolean("full", true))
        }
        expenses = arr(p.getString("exp", "[]")).map {
            Expense(it.getLong("id"), it.getLong("day"), it.getString("kind"), it.optDouble("amt", 0.0),
                it.optInt("odo", -1).takeIf { o -> o >= 0 }, it.optString("note"))
        }
        val today = today()
        lastOdoKm = p.getInt("odo", -1).takeIf { it >= 0 }
        reminders = if (p.contains("rem")) arr(p.getString("rem", "[]")).map {
            Reminder(it.getLong("id"), it.getString("name"),
                it.optLong("day", Long.MIN_VALUE).takeIf { d -> d != Long.MIN_VALUE },
                it.optInt("km", -1).takeIf { k -> k >= 0 },
                it.optInt("everyM", -1).takeIf { k -> k > 0 }, it.optInt("everyKm", -1).takeIf { k -> k > 0 })
        } else GarageMath.defaultReminders(lastOdoKm, today)
        calibration = p.getFloat("cal", 1f).toDouble()
        calibrationSamples = p.getInt("calN", 0)
        sinceFill.restore(p.getFloat("sfKm", 0f).toDouble(), p.getFloat("sfL", 0f).toDouble(), p.getFloat("sfS", 0f).toDouble())
        sinceFillStartOdo = p.getInt("sfOdo", -1).takeIf { it >= 0 }
    }

    /** Local calendar day number (days since 1970-01-01 in the phone's time zone). */
    fun today(): Long {
        val now = System.currentTimeMillis()
        return (now + java.util.TimeZone.getDefault().getOffset(now)) / 86_400_000L
    }

    private fun arr(s: String?): List<JSONObject> = try {
        val a = JSONArray(s ?: "[]"); (0 until a.length()).map { a.getJSONObject(it) }
    } catch (_: Exception) { emptyList() }

    @Synchronized
    fun save() {
        if (!::app.isInitialized) return
        val f = JSONArray(); fills.forEach { x ->
            f.put(JSONObject().put("id", x.id).put("day", x.epochDay).put("l", x.litres).put("amt", x.amount)
                .put("odo", x.odoKm ?: -1).put("full", x.full)) }
        val e = JSONArray(); expenses.forEach { x ->
            e.put(JSONObject().put("id", x.id).put("day", x.epochDay).put("kind", x.kind).put("amt", x.amount)
                .put("odo", x.odoKm ?: -1).put("note", x.note)) }
        val r = JSONArray(); reminders.forEach { x ->
            r.put(JSONObject().put("id", x.id).put("name", x.name).put("day", x.dueEpochDay ?: Long.MIN_VALUE)
                .put("km", x.dueKm ?: -1).put("everyM", x.everyMonths ?: -1).put("everyKm", x.everyKm ?: -1)) }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("fills", f.toString()).putString("exp", e.toString()).putString("rem", r.toString())
            .putFloat("cal", calibration.toFloat()).putInt("calN", calibrationSamples)
            .putFloat("sfKm", sinceFill.distanceKm.toFloat()).putFloat("sfL", sinceFill.rawLitres.toFloat())
            .putFloat("sfS", sinceFill.seconds.toFloat()).putInt("sfOdo", sinceFillStartOdo ?: -1)
            .putInt("odo", lastOdoKm ?: -1)
            .apply()
    }

    /** Odometer from the cluster (km). */
    fun onOdometer(km: Int) {
        if (!::app.isInitialized || km <= 0 || km == lastOdoKm) return
        lastOdoKm = km
        if (sinceFillStartOdo == null) sinceFillStartOdo = km
    }

    /**
     * Record a fill-up. On a full fill-up, learn the calibration from how much fuel the
     * model thinks was used since the previous full fill-up. Returns a message for the UI.
     */
    @Synchronized
    fun addFill(litres: Double, amount: Double, odoKm: Int?, full: Boolean): String {
        val f = FillUp(System.currentTimeMillis(), today(), litres, amount, odoKm, full)
        val hadFull = fills.any { it.full }
        fills = fills + f
        var msg = "Fill-up saved."
        if (full) {
            val odoDist = if (odoKm != null && sinceFillStartOdo != null) (odoKm - sinceFillStartOdo!!).toDouble() else null
            val coverage = if (odoDist != null && odoDist > 0) (sinceFill.distanceKm / odoDist).coerceAtMost(1.2) else 0.0
            val partialSince = fills.filter { !it.full && it.id > (fills.filter { x -> x.full && x.id < f.id }.maxOfOrNull { x -> x.id } ?: 0) }
                .sumOf { it.litres }
            val newCal = if (hadFull) FuelModel.recalibrate(calibration, calibrationSamples, litres + partialSince, sinceFill.rawLitres, coverage) else null
            if (newCal != null) {
                calibration = newCal; calibrationSamples++
                msg = "Fill-up saved. Live mileage recalibrated (%d fill-up%s).".format(calibrationSamples, if (calibrationSamples > 1) "s" else "")
            } else if (hadFull && coverage < 0.85) {
                msg = "Fill-up saved. Not used for calibration: the adapter saw only %d%% of the distance since the last full tank."
                    .format((coverage * 100).toInt())
            } else if (!hadFull) {
                msg = "Fill-up saved. Fill to full again next time to start measuring mileage."
            }
            sinceFill.reset()
            sinceFillStartOdo = odoKm ?: lastOdoKm
        }
        save()
        return msg
    }

    fun addExpense(kind: String, amount: Double, odoKm: Int?, note: String) {
        expenses = expenses + Expense(System.currentTimeMillis(), today(), kind, amount, odoKm, note); save()
    }

    fun deleteFill(id: Long) { fills = fills.filter { it.id != id }; save() }
    fun deleteExpense(id: Long) { expenses = expenses.filter { it.id != id }; save() }

    fun upsertReminder(r: Reminder) { reminders = reminders.filter { it.id != r.id } + r; save() }
    fun deleteReminder(id: Long) { reminders = reminders.filter { it.id != id }; save() }

    fun markDone(r: Reminder) {
        val n = GarageMath.next(r, today(), lastOdoKm)
        reminders = reminders.filter { it.id != r.id } + listOfNotNull(n); save()
    }
}
