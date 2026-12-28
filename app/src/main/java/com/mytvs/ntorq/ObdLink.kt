package com.mytvs.ntorq

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Always-on, read-only link to the ELM327 adapter during rides.
 *
 * Connects to the saved adapter whenever the scooter is connected (or the engine screen
 * is open), polls the dashboard readings several times a second (several PIDs per CAN
 * request when the ECU allows it), checks for fault codes every 30 s, and feeds the
 * mileage model. Reconnects on its own. Every request passes ObdProtocol.isAllowed.
 */
object ObdLink {
    private val SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val main = Handler(Looper.getMainLooper())
    private const val PREFS = "obd"
    private lateinit var app: Context

    enum class State(val label: String) {
        OFF("Off"), NO_ADAPTER("No adapter chosen"), CONNECTING("Connecting…"),
        LIVE("Live"), RETRYING("Adapter not reachable — retrying"), NO_ECU("Adapter on, scooter not answering")
    }

    @Volatile var state = State.OFF; private set
    @Volatile var detail = ""; private set
    @Volatile private var wanted = false
    private var worker: Thread? = null
    private var sock: BluetoothSocket? = null
    private var inp: InputStream? = null
    private var out: OutputStream? = null
    private var multi = true

    // ---- latest data (PID → value), engine info, diagnosis
    val values = java.util.concurrent.ConcurrentHashMap<Int, Double>()
    @Volatile var updatedAt = 0L; private set
    @Volatile var mil = false; private set
    @Volatile var reportedCodes = 0; private set
    @Volatile var stored: List<String> = emptyList(); private set
    @Volatile var pending: List<String> = emptyList(); private set
    @Volatile var readiness: List<Pair<String, Boolean>> = emptyList(); private set   // monitor → complete
    @Volatile var lastScanAt = 0L; private set
    @Volatile var vin: String? = null; private set
    @Volatile var calId: String? = null; private set
    @Volatile var ecuName: String? = null; private set
    @Volatile var supported: Set<Int> = emptySet(); private set

    // ---- mileage + automatic trip recording
    @Volatile var litresPerHour = 0.0; private set
    @Volatile var kmPerLitre: Double? = null; private set
    @Volatile var current: TripBuilder? = null; private set
    private var restVolt: Double? = null
    private var lastSampleAt = 0L
    private var smoothLph = 0.0
    val tripKm: Double get() = current?.km ?: 0.0
    val tripLitres: Double get() = current?.rawLitres ?: 0.0
    val tripKmPerLitre: Double? get() = current?.let { if (it.km < 0.5 || it.rawLitres < 0.01) null else it.km / it.rawLitres }

    // ---- history for graphs (≈ last 2 minutes)
    class Series(val cap: Int = 240) {
        private val d = ArrayDeque<Float>()
        @Synchronized fun add(v: Float) { d.addLast(v); while (d.size > cap) d.removeFirst() }
        @Synchronized fun snapshot(): FloatArray = d.toFloatArray()
    }
    val rpmHist = Series(); val speedHist = Series(); val throttleHist = Series(); val kmplHist = Series()

    var onUpdate: (() -> Unit)? = null
    private var lastUiPost = 0L

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        History.init(app)
    }

    val adapterAddress: String? get() = if (::app.isInitialized)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("addr", null) else null
    val adapterName: String? get() = if (::app.isInitialized)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("name", null) else null

    fun saveAdapter(address: String, name: String?) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("addr", address).putString("name", name).apply()
    }

    private fun log(s: String) = FrameLog.add("OBD", s)
    private fun set(s: State, d: String = "") { state = s; detail = d; postUi(true) }
    private fun postUi(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastUiPost < 400) return
        lastUiPost = now
        main.post { onUpdate?.invoke() }
    }

    // ------------------------------------------------------------ lifecycle

    /** Start (or keep) the link running. Safe to call repeatedly. */
    fun start(ctx: Context) {
        init(ctx)
        if (adapterAddress == null) { set(State.NO_ADAPTER); return }
        if (Build.VERSION.SDK_INT >= 31 && app.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            set(State.OFF, "Bluetooth permission needed"); return
        }
        if (ObdTest.running) return
        wanted = true
        if (worker?.isAlive == true) return
        worker = thread(name = "obd-link") { loop() }
    }

    fun stop() {
        wanted = false
        try { sock?.close() } catch (_: Exception) {}
        finishTrip()
        set(State.OFF)
    }

    private fun loop() {
        var fails = 0
        while (wanted) {
            try {
                set(State.CONNECTING, adapterName ?: "")
                connect()
                fails = 0
                if (!setup()) { set(State.NO_ECU, "Is the ignition on?"); closeQuietly(); sleep(8000); continue }
                set(State.LIVE)
                poll()
            } catch (e: Exception) {
                if (!wanted) break
                fails++
                log("link error: ${e.javaClass.simpleName}: ${e.message}")
                set(State.RETRYING, if (fails > 2) "Plugged in and ignition on?" else "")
            } finally {
                closeQuietly()
            }
            // A short adapter drop doesn't end the ride; 90 s without engine data does.
            current?.let { if (System.currentTimeMillis() - it.lastEngineOnMs > 90_000) finishTrip() }
            // Back off: quick retries first, then every 20 s (the adapter is powered by the scooter).
            sleep(if (fails < 3) 4000L else 20000L)
        }
        if (state != State.NO_ADAPTER) set(State.OFF)
    }

    private fun sleep(ms: Long) { val end = System.currentTimeMillis() + ms; while (wanted && System.currentTimeMillis() < end) Thread.sleep(200) }

    private fun closeQuietly() { try { sock?.close() } catch (_: Exception) {}; sock = null; inp = null; out = null }

    @SuppressLint("MissingPermission")
    private fun connect() {
        val bm = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val d = bm.adapter.getRemoteDevice(adapterAddress)
        try { bm.adapter.cancelDiscovery() } catch (_: Exception) {}
        var last: Exception? = null
        for (secure in listOf(true, false)) {
            try {
                val s = if (secure) d.createRfcommSocketToServiceRecord(SPP) else d.createInsecureRfcommSocketToServiceRecord(SPP)
                s.connect()
                sock = s; inp = s.inputStream; out = s.outputStream
                log("connected to ${d.address} (${if (secure) "secure" else "insecure"})")
                return
            } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("connect failed")
    }

    private fun cmd(c: String, timeoutMs: Long = 2500): String {
        require(ObdProtocol.isAllowed(c)) { "blocked request $c" }
        val o = out ?: throw java.io.IOException("not connected")
        val i = inp ?: throw java.io.IOException("not connected")
        while (i.available() > 0) i.read()
        o.write((c + "\r").toByteArray()); o.flush()
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (i.available() > 0) {
                val ch = i.read()
                if (ch < 0) throw java.io.IOException("adapter closed")
                if (ch == '>'.code) return sb.toString()
                sb.append(ch.toChar())
            } else Thread.sleep(3)
        }
        throw java.io.IOException("timeout on $c")
    }

    /** Adapter setup + find the ECU. Returns false if the scooter doesn't answer. */
    private fun setup(): Boolean {
        cmd("ATZ", 4000); Thread.sleep(500)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT2")) cmd(c)
        // Known from the OBD test: CAN 11-bit 500 kbit/s. Try it first, then automatic.
        var ok = false
        for (p in listOf("6", "0")) {
            cmd("ATSP$p")
            val r = try { cmd("0100", 10000) } catch (_: Exception) { "" }
            if (!ObdProtocol.isError(r) && ObdProtocol.pidData(r, 1, 0) != null) { ok = true; break }
        }
        if (!ok) return false
        // Supported PIDs (once per connection).
        val sup = HashSet<Int>()
        var base = 0
        while (base <= 0xC0) {
            val d = ObdProtocol.pidData(cmd("01%02X".format(base), 3000), 1, base) ?: break
            val s = ObdProtocol.supported(base, d); sup.addAll(s)
            if ((base + 0x20) !in s) break
            base += 0x20
        }
        supported = sup
        // Can we ask for several PIDs at once? (CAN ECUs usually allow up to 6.)
        multi = try { ObdProtocol.multiPid(cmd("010C0D"), listOf(0x0C, 0x0D)).size == 2 } catch (_: Exception) { false }
        log("live: ${sup.size} PIDs, multi-PID ${if (multi) "yes" else "no"}")
        if (vin == null) runCatching {
            vin = ObdProtocol.vin(cmd("0902", 5000))
            calId = ObdProtocol.ascii(cmd("0904", 5000), 4)
            ecuName = ObdProtocol.ascii(cmd("090A", 5000), 0x0A)
        }
        scanCodes()
        return true
    }

    private val FAST = listOf(0x0C, 0x0D, 0x11, 0x0B, 0x0F, 0x06)
    private val SLOW = listOf(0x5C, 0x42, 0x04, 0x0E, 0x14, 0x45, 0x1F, 0x33)

    private var timeouts = 0

    /**
     * One request that tolerates a missed answer: the adapter is brought back to its
     * prompt and the link kept. Only several misses in a row drop the connection.
     */
    private fun ask(c: String, timeoutMs: Long = 1500): String? = try {
        cmd(c, timeoutMs).also { timeouts = 0 }
    } catch (e: java.io.IOException) {
        if (e.message?.startsWith("timeout") != true) throw e
        timeouts++
        log("no answer to $c (${timeouts}×) — resyncing adapter")
        resync()
        if (timeouts >= 4) throw e
        null
    }

    /** Interrupt a stuck request and wait for the ">" prompt again. */
    private fun resync() {
        val o = out ?: return; val i = inp ?: return
        try {
            o.write("\r".toByteArray()); o.flush()
            val end = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < end) {
                if (i.available() > 0) { if (i.read() == '>'.code) break } else Thread.sleep(5)
            }
            Thread.sleep(50)
            while (i.available() > 0) i.read()
        } catch (_: Exception) {}
    }

    private fun read(pids: List<Int>) {
        val want = pids.filter { it in supported }
        if (want.isEmpty()) return
        if (multi) {
            for (group in ObdProtocol.singleFrameGroups(want)) {
                val r = ask("01" + group.joinToString("") { "%02X".format(it) }) ?: run {
                    if (group.size > 1) { multi = false; log("multi-PID request unanswered — switching to single requests") }
                    null
                }
                if (r == null) { if (!multi) readSingle(group); continue }
                val got = ObdProtocol.multiPid(r, group)
                if (got.isEmpty() && group.size > 1) { multi = false; log("multi-PID answers empty — switching to single requests"); readSingle(group); continue }
                got.forEach { (p, d) -> ObdProtocol.PIDS[p]?.decode?.invoke(d)?.let { values[p] = it } }
            }
        } else readSingle(want)
    }

    private fun readSingle(pids: List<Int>) {
        for (p in pids) {
            val d = ObdProtocol.pidData(ask("01%02X".format(p)) ?: continue, 1, p) ?: continue
            ObdProtocol.PIDS[p]?.decode?.invoke(d)?.let { values[p] = it }
        }
    }

    private fun poll() {
        var n = 0
        var lastScan = System.currentTimeMillis()
        lastSampleAt = 0L
        timeouts = 0
        while (wanted) {
            read(FAST)
            if (n % 8 == 0) read(SLOW)
            n++
            sample()
            if (rescan || System.currentTimeMillis() - lastScan > 30000) {
                if (rescan) lastScanAt = 0L
                rescan = false
                scanCodes(); lastScan = System.currentTimeMillis()
            }
            postUi()
        }
    }

    /** MIL + readiness every 30 s; full code read when the ECU reports any, or every 5 min. */
    private fun scanCodes() {
        val d = ObdProtocol.pidData(cmd("0101"), 1, 1)
        ObdProtocol.milStatus(d)?.let { (m, c) -> mil = m; reportedCodes = c }
        readiness = ObdProtocol.readiness(d)
        val due = System.currentTimeMillis() - lastScanAt > 300_000
        if (reportedCodes > 0 || mil || due || lastScanAt == 0L) {
            val s = cmd("03", 4000); stored = if (ObdProtocol.isError(s)) emptyList() else ObdProtocol.dtcs(s, 3)
            val p = cmd("07", 4000); pending = if (ObdProtocol.isError(p)) emptyList() else ObdProtocol.dtcs(p, 7)
            lastScanAt = System.currentTimeMillis()
            if (stored.isNotEmpty() || pending.isNotEmpty()) History.onCodes(stored, pending)
            if (stored.isNotEmpty() || pending.isNotEmpty()) log("fault codes: stored $stored pending $pending")
        }
    }

    private fun sample() {
        val now = System.currentTimeMillis()
        updatedAt = now
        val rpm = values[0x0C] ?: 0.0
        val speed = values[0x0D] ?: 0.0
        val volt = values[0x42]
        val raw = FuelModel.rawLitresPerHour(values[0x0B] ?: 0.0, values[0x0F] ?: 25.0, rpm, values[0x06] ?: 0.0)
        smoothLph = if (smoothLph == 0.0) raw else smoothLph * 0.7 + raw * 0.3
        litresPerHour = smoothLph
        kmPerLitre = FuelModel.kmPerLitre(speed, litresPerHour)
        val dt = if (lastSampleAt > 0) (now - lastSampleAt) / 1000.0 else 0.0
        lastSampleAt = now

        // Automatic trips: start when the engine runs, end after 90 s with the engine off.
        var t = current
        if (t == null && rpm < 300 && volt != null) restVolt = volt          // battery before starting
        if (t == null && rpm >= 300) {
            t = TripBuilder(now, History.odoKm, restVolt); current = t; restVolt = null
            FrameLog.add("TRIP", "started")
        }
        t?.add(now, dt, speed, rpm, raw, values[0x5C], volt)
        if (t != null && rpm < 300 && now - t.lastEngineOnMs > 90_000) finishTrip()

        rpmHist.add(rpm.toFloat()); speedHist.add(speed.toFloat())
        throttleHist.add((values[0x11] ?: 0.0).toFloat()); kmplHist.add((kmPerLitre ?: 0.0).toFloat())
    }

    @Synchronized
    private fun finishTrip() {
        val t = current ?: return
        current = null
        if (t.meaningful()) History.addTrip(t.build(System.currentTimeMillis(), History.odoKm))
    }

    @Volatile private var rescan = false
    fun rescanSoon() { rescan = true }

    /** True while the link holds the adapter (the OBD test must wait for it to let go). */
    val busy: Boolean get() = worker?.isAlive == true
}
