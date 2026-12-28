package com.mytvs.ntorq

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Engine screen: live dashboard, check-engine health, automatic history + report. */
class EngineActivity : AppCompatActivity() {
    private val bg = Color.parseColor("#0B0F14")
    private val card = Color.parseColor("#151B23")
    private val stroke = Color.parseColor("#222B36")
    private val fg = Color.parseColor("#F2F5F8")
    private val muted = Color.parseColor("#8A97A6")
    private val accent = Color.parseColor("#2ED3B7")
    private val amber = Color.parseColor("#FFB547")
    private val red = Color.parseColor("#FF6B6B")
    private val field = Color.parseColor("#1D2530")

    private val main = Handler(Looper.getMainLooper())
    private lateinit var body: LinearLayout
    private lateinit var pill: TextView
    private val tabs = ArrayList<TextView>()
    private var tab = 0

    // dashboard views refreshed in place
    private val tileValues = HashMap<Int, TextView>()
    private var kmplView: TextView? = null
    private var kmplSub: TextView? = null
    private var tripView: TextView? = null
    private var sparks = ArrayList<Spark>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, r: Int, s: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(r).toFloat(); if (s != null) setStroke(dp(1), s)
    }
    private fun text(size: Float, color: Int, bold: Boolean = false, s: String = "") = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private fun label(s: String) = text(11f, muted, true, s.uppercase()).apply { letterSpacing = 0.18f }
    private fun cardBox() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = rounded(card, 20, stroke)
        setPadding(dp(18), dp(16), dp(18), dp(16))
    }
    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(top) }
    private fun button(s: String, fill: Int, tc: Int, onClick: () -> Unit) = TextView(this).apply {
        text = s; textSize = 14f; gravity = Gravity.CENTER; setTextColor(tc)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), rounded(fill, 14), null)
        isClickable = true; setOnClickListener { onClick() }
    }
    private fun row(vararg v: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        v.forEachIndexed { i, x -> addView(x, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(8) }) }
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ObdLink.init(this)
        window.statusBarColor = bg
        val scroll = ScrollView(this).apply { setBackgroundColor(bg); isFillViewport = true }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(28)) }
        scroll.addView(col)

        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(26f, fg, true, "Engine"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        pill = text(12f, bg, true).apply { setPadding(dp(12), dp(6), dp(12), dp(6)) }
        head.addView(pill)
        col.addView(head)

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = rounded(card, 14, stroke); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        listOf("Dashboard", "Health", "History").forEachIndexed { i, n ->
            val t = text(14f, fg, true, n).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(10)); isClickable = true
                setOnClickListener { tab = i; build() }
            }
            tabs.add(t)
            tabRow.addView(t, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        col.addView(tabRow, lp(16))
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(body, lp(14))
        setContentView(scroll)
        tab = intent.getIntExtra("tab", 0)
        build()
    }

    override fun onResume() {
        super.onResume()
        ObdLink.onUpdate = { refresh() }
        ObdLink.start(this)            // also connects when the scooter link isn't up yet
        main.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        ObdLink.onUpdate = null
        main.removeCallbacks(ticker)
        // Keep the link only while riding (scooter connected); otherwise free the adapter.
        if (Scooter.gatt == null) ObdLink.stop()
    }

    private val ticker = object : Runnable { override fun run() { refresh(); main.postDelayed(this, 1000) } }

    private fun build() {
        tabs.forEachIndexed { i, t ->
            t.background = if (i == tab) rounded(Color.parseColor("#22313D"), 11) else null
            t.setTextColor(if (i == tab) accent else muted)
        }
        body.removeAllViews(); tileValues.clear(); sparks.clear(); kmplView = null; kmplSub = null; tripView = null
        when (tab) { 0 -> buildDashboard(); 1 -> buildHealth(); else -> buildLog() }
        refresh()
    }

    private fun refresh() {
        val st = ObdLink.state
        pill.text = st.label.uppercase()
        pill.background = rounded(when (st) { ObdLink.State.LIVE -> accent; ObdLink.State.OFF, ObdLink.State.NO_ADAPTER -> muted; else -> amber }, 20)
        if (tab != 0) return
        val v = ObdLink.values
        fun f(p: Int, fmt: String) = v[p]?.let { fmt.format(it) } ?: "—"
        val shown = mapOf(
            0x0C to f(0x0C, "%.0f"), 0x0D to f(0x0D, "%.0f"), 0x11 to f(0x11, "%.0f"), 0x5C to f(0x5C, "%.0f"),
            0x42 to f(0x42, "%.1f"), 0x0F to f(0x0F, "%.0f"), 0x0B to f(0x0B, "%.0f"), 0x04 to f(0x04, "%.0f"),
            0x0E to f(0x0E, "%.0f"), 0x06 to f(0x06, "%+.0f"), 0x14 to f(0x14, "%.2f"),
        )
        shown.forEach { (p, s) -> tileValues[p]?.text = s }
        // Always kmpl: live while moving; when standing, this ride's average (or the overall average).
        val k = ObdLink.kmPerLitre
        val rideAvg = ObdLink.tripKmPerLitre
        val allAvg = HistoryMath.summary(History.trips).kmPerLitre
        val (num, note) = when {
            st == ObdLink.State.LIVE && k != null -> k to "kmpl now (estimate)"
            rideAvg != null -> rideAvg to "kmpl · this ride's average (estimate)"
            allAvg != null -> allAvg to "kmpl · average of all rides (estimate)"
            else -> null to if (st == ObdLink.State.LIVE) "kmpl · shows once you start riding" else "kmpl · waiting for engine data"
        }
        kmplView?.text = num?.let { "%.0f".format(it) } ?: "—"
        kmplSub?.text = note
        tripView?.text = if (ObdLink.current == null) "This ride starts when the engine runs" else
            "This ride  %.1f km · %.2f L · %s".format(ObdLink.tripKm, ObdLink.tripLitres,
                ObdLink.tripKmPerLitre?.let { "%.0f kmpl avg".format(it) } ?: "— kmpl avg")
        sparks.forEach { it.invalidate() }
    }

    // ------------------------------------------------------------ dashboard

    private fun buildDashboard() {
        adapterCard()
        val m = cardBox()
        m.addView(label("Mileage"))
        val big = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        kmplView = text(54f, accent, true, "—")
        big.addView(kmplView)
        m.addView(big, lp(2))
        kmplSub = text(13f, muted, false, "")
        m.addView(kmplSub)
        tripView = text(14f, fg, false, "")
        m.addView(tripView, lp(10))
        body.addView(m)

        val tiles = listOf(
            0x0C to ("RPM" to ""), 0x0D to ("Speed" to "km/h"), 0x11 to ("Throttle" to "%"), 0x5C to ("Engine oil" to "°C"),
            0x42 to ("Battery" to "V"), 0x0F to ("Intake air" to "°C"), 0x0B to ("Intake pressure" to "kPa"),
            0x04 to ("Engine load" to "%"), 0x0E to ("Ignition advance" to "°"), 0x06 to ("Fuel trim" to "%"),
            0x14 to ("O2 sensor" to "V"),
        )
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tiles.chunked(2).forEach { pair ->
            val views = pair.map { (pid, lu) ->
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; background = rounded(card, 16, stroke)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    addView(label(lu.first))
                    val r = LinearLayout(this@EngineActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
                    val v = text(24f, fg, true, "—"); tileValues[pid] = v
                    r.addView(v); r.addView(text(12f, muted, false, "  " + lu.second))
                    addView(r)
                }
            }.toTypedArray()
            grid.addView(if (views.size == 2) row(*views) else row(views[0], View(this)), lp(8))
        }
        body.addView(grid, lp(6))

        val g = cardBox()
        g.addView(label("Last 2 minutes"))
        listOf(Triple("RPM", ObdLink.rpmHist, accent), Triple("Speed km/h", ObdLink.speedHist, fg), Triple("kmpl", ObdLink.kmplHist, amber))
            .forEach { (n, s, c) ->
                g.addView(text(12f, muted, false, n), lp(10))
                val sp = Spark(this, s, c); sparks.add(sp)
                g.addView(sp, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)))
            }
        body.addView(g, lp(14))
        body.addView(text(12f, muted, false,
            "Mileage is estimated from intake pressure, air temperature and RPM, because the engine computer has no " +
                "fuel-flow sensor — expect it within roughly 15–20 % of the real figure. Rides are recorded automatically."), lp(12))
    }

    private fun adapterCard() {
        val c = cardBox()
        c.addView(label("OBD adapter"))
        val name = ObdLink.adapterName ?: "None chosen"
        c.addView(text(15f, fg, true, name), lp(4))
        c.addView(text(13f, muted, false, ObdLink.state.label + if (ObdLink.detail.isNotBlank()) " · ${ObdLink.detail}" else ""), lp(2))
        if (ObdLink.adapterAddress == null) {
            c.addView(button("Choose adapter", accent, bg) { chooseAdapter() }, lp(10))
        } else {
            c.addView(text(12f, accent, false, "Change adapter").apply { setPadding(0, dp(8), 0, 0); setOnClickListener { chooseAdapter() } })
        }
        body.addView(c, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun chooseAdapter() {
        val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val list = try { bt.bondedDevices.filter { it.type != android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE && !(it.name ?: "").startsWith("TVS") } }
        catch (_: Exception) { emptyList() }
        if (list.isEmpty()) { toast("Pair the OBD adapter in Android Bluetooth settings first (PIN 1234)"); return }
        AlertDialog.Builder(this).setTitle("Choose the OBD adapter")
            .setItems(list.map { "${it.name ?: "Unknown"}  (${it.address})" }.toTypedArray()) { _, i ->
                ObdLink.stop(); ObdLink.saveAdapter(list[i].address, list[i].name); ObdLink.start(this); build()
            }.setNegativeButton("Cancel", null).show()
    }

    // ------------------------------------------------------------ health

    private fun buildHealth() {
        val c = cardBox()
        val mil = ObdLink.mil
        val codes = (ObdLink.stored + ObdLink.pending).distinct()
        val live = ObdLink.lastScanAt > 0
        c.addView(label("Check-engine light"))
        c.addView(text(22f, if (mil) red else if (codes.isNotEmpty()) amber else accent, true,
            when { !live -> "Not scanned yet"; mil -> "ON"; codes.isNotEmpty() -> "Off, but codes stored"; else -> "Off · no fault codes" }), lp(4))
        if (live) c.addView(text(12f, muted, false, "Last scan " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(ObdLink.lastScanAt))), lp(2))
        c.addView(button("Scan again", field, fg) {
            if (ObdLink.state != ObdLink.State.LIVE) toast("Start the scooter with the adapter plugged in") else { ObdLink.rescanSoon(); toast("Scanning…"); main.postDelayed({ build() }, 3000) }
        }, lp(12))
        body.addView(c)

        for (code in codes) {
            val i = DtcInfo.explain(code)
            val k = cardBox()
            val pendingOnly = code in ObdLink.pending && code !in ObdLink.stored
            k.addView(text(20f, fg, true, code + if (pendingOnly) "  (pending)" else ""))
            k.addView(text(15f, fg, false, i.title), lp(2))
            k.addView(text(13f, when (i.severity) { DtcInfo.Severity.HIGH -> red; DtcInfo.Severity.MEDIUM -> amber; else -> accent }, true, i.severity.label), lp(8))
            k.addView(label(if (i.specific) "Likely causes — cheapest first" else "What to do"), lp(10))
            i.causes.forEachIndexed { n, s -> k.addView(text(14f, fg, false, "${n + 1}. $s"), lp(4)) }
            k.addView(text(12f, accent, false, "Search this code ›").apply {
                setPadding(0, dp(10), 0, 0)
                setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode("$code TVS scooter")))) }
            })
            if (pendingOnly) k.addView(text(12f, muted, false, "Pending = seen once; it becomes stored if it happens again."), lp(6))
            body.addView(k, lp(12))
        }

        if (ObdLink.readiness.isNotEmpty()) {
            val r = cardBox()
            r.addView(label("Emission self-tests"))
            ObdLink.readiness.forEach { (n, ok) -> r.addView(text(14f, if (ok) fg else amber, false, (if (ok) "✓  " else "…  ") + n + if (ok) "" else " — not finished yet"), lp(6)) }
            r.addView(text(12f, muted, false, "Tests finish on their own after a normal ride. Unfinished tests right after a battery disconnect are normal."), lp(10))
            body.addView(r, lp(12))
        }

        val info = cardBox()
        info.addView(label("Engine computer"))
        fun line(k: String, v: String?) { if (v != null) info.addView(text(14f, fg, false, "$k  ·  $v"), lp(6)) }
        line("VIN", ObdLink.vin); line("Software", ObdLink.calId); line("Name", ObdLink.ecuName)
        ObdLink.values[0x1F]?.let { line("Running for", "%d min %02d s".format(it.toInt() / 60, it.toInt() % 60)) }
        line("Readings available", ObdLink.supported.size.takeIf { it > 0 }?.toString())
        if (ObdLink.vin == null) info.addView(text(13f, muted, false, "Connect with the engine on to read these."), lp(6))
        body.addView(info, lp(12))
        body.addView(text(12f, muted, false, "This app only reads from the scooter. It never clears codes or changes settings — " +
            "a fixed fault clears itself, or the service centre can clear it."), lp(12))
    }

    // ------------------------------------------------------------ history

    private fun buildLog() {
        val df = SimpleDateFormat("d MMM", Locale.getDefault())
        val tf = SimpleDateFormat("d MMM, h:mm a", Locale.getDefault())
        val r = cardBox()
        r.addView(label("Report"))
        r.addView(text(14f, fg, false, "A PDF with the vehicle details, engine health, fault-code history, riding summary, battery check and recent trips — ready to share with a mechanic or keep."), lp(6))
        r.addView(button("Generate report", accent, bg) {
            try { startActivity(Report.build(this)) } catch (e: Exception) { toast("Couldn't make the report: ${e.message}") }
        }, lp(12))
        body.addView(r)

        val all = History.trips
        val s = HistoryMath.summary(all)
        val c = cardBox()
        c.addView(label("Recorded automatically"))
        if (all.isEmpty()) c.addView(text(14f, muted, false, "Nothing yet. Rides are recorded whenever the OBD adapter is connected and the engine runs."), lp(6))
        else {
            c.addView(text(22f, fg, true, "%,.0f km · %d rides".format(s.km, s.trips)), lp(4))
            c.addView(text(13f, muted, false, "since ${df.format(Date(all.first().startMs))} · %.1f h riding".format(s.hours)), lp(2))
            s.kmPerLitre?.let { c.addView(text(14f, fg, false, "Estimated mileage  %.0f kmpl".format(it)), lp(10)) }
            c.addView(text(14f, fg, false, "Top speed  %.0f km/h".format(s.maxSpeed) + (s.maxOil?.let { "   ·   hottest oil  %.0f °C".format(it) } ?: "")), lp(4))
            HistoryMath.batteryNote(s)?.let { c.addView(text(14f, fg, false, it), lp(4)) }
        }
        History.odoKm?.let { c.addView(text(13f, muted, false, "Odometer %,.1f km (from the cluster)".format(it)), lp(10)) }
        body.addView(c, lp(12))

        val f = cardBox()
        f.addView(label("Fault codes seen"))
        if (History.faults.isEmpty()) f.addView(text(14f, muted, false, "None recorded."), lp(6))
        History.faults.sortedByDescending { it.lastMs }.forEach {
            f.addView(text(14f, fg, true, "${it.code} — ${DtcInfo.explain(it.code).title}"), lp(8))
            f.addView(text(12f, muted, false, "first ${df.format(Date(it.firstMs))} · last ${df.format(Date(it.lastMs))}" + if (it.pending) " · pending only" else ""))
        }
        body.addView(f, lp(12))

        val t = cardBox()
        t.addView(label("Recent rides"))
        if (all.isEmpty()) t.addView(text(14f, muted, false, "—"), lp(6))
        all.takeLast(30).reversed().forEach { x ->
            t.addView(text(14f, fg, true, tf.format(Date(x.startMs))), lp(10))
            t.addView(text(13f, muted, false, listOfNotNull("%.1f km".format(x.km), "%.0f min".format(x.durationS / 60),
                x.avgMovingKmh()?.let { "%.0f km/h avg".format(it) }, x.kmPerLitre()?.let { "%.0f kmpl est.".format(it) },
                x.maxOilC?.let { "oil %.0f °C".format(it) }).joinToString(" · ")))
        }
        body.addView(t, lp(12))
    }
}

/** Tiny line graph of a history series. */
class Spark(ctx: Context, private val s: ObdLink.Series, color: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; strokeWidth = 4f; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val base = Paint().apply { this.color = Color.parseColor("#222B36"); strokeWidth = 2f }
    private val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.parseColor("#8A97A6"); textSize = 26f; textAlign = Paint.Align.RIGHT }
    override fun onDraw(c: Canvas) {
        val d = s.snapshot()
        c.drawLine(0f, height - 1f, width.toFloat(), height - 1f, base)
        if (d.size < 2) return
        val max = maxOf(d.max(), 1f); val min = minOf(d.min(), 0f)
        val path = Path()
        d.forEachIndexed { i, v ->
            val x = i * width.toFloat() / (s.cap - 1)
            val y = height - 4 - (v - min) / (max - min) * (height - 8)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        c.drawPath(path, p)
        c.drawText("%.0f".format(max), width.toFloat() - 4, 26f, t)
    }
}
