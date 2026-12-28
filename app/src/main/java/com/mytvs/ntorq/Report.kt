package com.mytvs.ntorq

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Builds a shareable PDF health report from what the app has recorded. */
object Report {
    private const val W = 595; private const val H = 842; private const val M = 44   // A4 in points

    private class Pen(val doc: PdfDocument) {
        var page: PdfDocument.Page? = null
        var y = 0f
        var n = 0
        val body = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10.5f; color = Color.rgb(30, 36, 44) }
        val small = Paint(body).apply { textSize = 9f; color = Color.rgb(100, 110, 120) }
        val bold = Paint(body).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
        val h1 = Paint(bold).apply { textSize = 20f }
        val h2 = Paint(bold).apply { textSize = 13f; color = Color.rgb(16, 120, 106) }
        val rule = Paint().apply { color = Color.rgb(220, 226, 232); strokeWidth = 1f }
        val red = Paint(bold).apply { color = Color.rgb(200, 50, 50) }

        fun newPage() {
            page?.let { finishFooter(it); doc.finishPage(it) }
            n++
            page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, n).create())
            y = M.toFloat()
        }
        private fun finishFooter(p: PdfDocument.Page) {
            p.canvas.drawText("Ntorq 150 report · page $n", M.toFloat(), (H - 24).toFloat(), small)
        }
        fun ensure(h: Float) { if (page == null || y + h > H - M) newPage() }
        fun line(s: String, p: Paint = body, indent: Float = 0f, gap: Float = 4f) {
            for (part in wrap(s, p, W - 2 * M - indent)) {
                ensure(p.textSize + gap)
                y += p.textSize
                page!!.canvas.drawText(part, M + indent, y, p)
                y += gap
            }
        }
        fun heading(s: String) {
            ensure(40f); y += 14
            line(s, h2, gap = 6f)
            page!!.canvas.drawLine(M.toFloat(), y, (W - M).toFloat(), y, rule); y += 8
        }
        fun kv(k: String, v: String) {
            ensure(16f); y += body.textSize
            page!!.canvas.drawText(k, M.toFloat(), y, small)
            val lines = wrap(v, body, W - 2 * M - 150f)
            page!!.canvas.drawText(lines.firstOrNull() ?: "", M + 150f, y, body)
            y += 5
            lines.drop(1).forEach { ensure(14f); y += body.textSize; page!!.canvas.drawText(it, M + 150f, y, body); y += 5 }
        }
        fun row(cols: List<String>, widths: List<Float>, p: Paint = body) {
            ensure(p.textSize + 5); y += p.textSize
            var x = M.toFloat()
            cols.forEachIndexed { i, c -> page!!.canvas.drawText(c, x, y, p); x += widths[i] }
            y += 5
        }
        fun close() { page?.let { finishFooter(it); doc.finishPage(it) }; page = null }

        private fun wrap(s: String, p: Paint, max: Float): List<String> {
            val out = ArrayList<String>()
            for (para in s.split("\n")) {
                var cur = ""
                for (w in para.split(" ")) {
                    val t = if (cur.isEmpty()) w else "$cur $w"
                    if (p.measureText(t) <= max) cur = t else { if (cur.isNotEmpty()) out.add(cur); cur = w }
                }
                out.add(cur)
            }
            return out
        }
    }

    /** Writes the PDF and returns a share intent for it. */
    fun build(ctx: Context): Intent {
        ObdLink.init(ctx)
        val df = SimpleDateFormat("d MMM yyyy", Locale.getDefault())
        val dtf = SimpleDateFormat("d MMM yyyy, h:mm a", Locale.getDefault())
        val doc = PdfDocument()
        val p = Pen(doc)
        p.newPage()
        p.line("Ntorq 150 — vehicle report", p.h1, gap = 6f)
        p.line("Generated ${dtf.format(Date())} by the Ntorq 150 companion app. Data read from the scooter's engine computer and instrument cluster.", p.small)

        // Vehicle
        p.heading("Vehicle")
        p.kv("Model", "TVS Ntorq 150 TFT")
        p.kv("VIN", ObdLink.vin ?: "not read yet (connect with the engine on)")
        p.kv("Engine software", ObdLink.calId ?: "—")
        p.kv("Engine computer", ObdLink.ecuName ?: "—")
        p.kv("Odometer", History.odoKm?.let { "%,.1f km (from the cluster)".format(it) } ?: "—")

        // Health now
        p.heading("Engine health")
        val scanned = ObdLink.lastScanAt > 0
        p.kv("Check-engine light", when { !scanned -> "not scanned in this session"; ObdLink.mil -> "ON"; else -> "off" })
        if (scanned) p.kv("Last scan", dtf.format(Date(ObdLink.lastScanAt)))
        val codes = (ObdLink.stored + ObdLink.pending).distinct()
        if (scanned) p.kv("Fault codes now", if (codes.isEmpty()) "none" else codes.joinToString())
        for (c in codes) {
            val i = DtcInfo.explain(c)
            p.y += 4
            p.line("$c — ${i.title}${if (c in ObdLink.pending && c !in ObdLink.stored) " (pending)" else ""}", if (i.severity == DtcInfo.Severity.HIGH) p.red else p.bold)
            p.line(i.severity.label, p.small, indent = 12f)
            i.causes.forEachIndexed { n, s -> p.line("${n + 1}. $s", indent = 12f, gap = 2f) }
        }
        if (ObdLink.readiness.isNotEmpty()) {
            val done = ObdLink.readiness.filter { it.second }.map { it.first }
            val todo = ObdLink.readiness.filter { !it.second }.map { it.first }
            p.kv("Emission self-tests", if (todo.isEmpty()) "all complete (${done.joinToString()})" else "not finished: ${todo.joinToString()}")
        }

        // Fault history
        p.heading("Fault code history")
        if (History.faults.isEmpty()) p.line("No fault codes recorded since the app started logging.")
        else History.faults.sortedByDescending { it.lastMs }.forEach {
            p.line("${it.code} — ${DtcInfo.explain(it.code).title}. First seen ${df.format(Date(it.firstMs))}, last seen ${df.format(Date(it.lastMs))}${if (it.pending) " (pending only)" else ""}.")
        }

        // Riding summary
        val all = History.trips
        val cutoff = System.currentTimeMillis() - 30L * 86_400_000
        val recent = all.filter { it.startMs >= cutoff }
        p.heading("Riding summary")
        if (all.isEmpty()) p.line("No trips recorded yet — trips are logged automatically whenever the OBD adapter is connected.")
        else {
            for ((name, list) in listOf("Last 30 days" to recent, "All recorded (since ${df.format(Date(all.first().startMs))})" to all)) {
                if (list.isEmpty()) continue
                val s = HistoryMath.summary(list)
                p.line(name, p.bold)
                p.kv("Trips", "%d · %.0f km · %.1f h".format(s.trips, s.km, s.hours))
                p.kv("Estimated mileage", s.kmPerLitre?.let { "%.0f kmpl (estimate)".format(it) } ?: "—")
                p.kv("Top speed", "%.0f km/h".format(s.maxSpeed))
                s.maxOil?.let { p.kv("Hottest engine oil", "%.0f °C".format(it)) }
            }
            val s = HistoryMath.summary(all)
            HistoryMath.batteryNote(s)?.let { p.y += 4; p.kv("Battery & charging", it) }

            p.heading("Recent trips")
            val w = listOf(110f, 60f, 60f, 70f, 80f, 80f)
            p.row(listOf("Date", "Distance", "Time", "Avg speed", "Est. kmpl", "Max oil temp"), w, p.small)
            all.takeLast(25).reversed().forEach { t ->
                p.row(listOf(SimpleDateFormat("d MMM, h:mm a", Locale.getDefault()).format(Date(t.startMs)),
                    "%.1f km".format(t.km), "%.0f min".format(t.durationS / 60),
                    t.avgMovingKmh()?.let { "%.0f km/h".format(it) } ?: "—",
                    t.kmPerLitre()?.let { "%.0f".format(it) } ?: "—",
                    t.maxOilC?.let { "%.0f °C".format(it) } ?: "—"), w)
            }
        }

        p.heading("Notes")
        p.line("Mileage is estimated from intake pressure, air temperature and RPM, because the engine computer has no fuel-flow sensor; expect it to be within roughly 15–20 % of the real figure.", p.small)
        p.line("The app only reads data. It never clears fault codes or changes any setting on the scooter.", p.small)
        p.close()

        val dir = File(ctx.cacheDir, "reports").apply { mkdirs() }
        val f = File(dir, "Ntorq150-report-${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())}.pdf")
        f.outputStream().use { doc.writeTo(it) }
        doc.close()
        FrameLog.add("APP", "report written: ${f.name} (${f.length() / 1024} KB, ${p.n} pages)")
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
        return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Ntorq 150 vehicle report")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Share report")
    }
}
