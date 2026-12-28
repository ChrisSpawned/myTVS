package com.mytvs.ntorq

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Main screen: scooter connection, engine summary, and developer tools
 * (export log, OBD test, and the Live map test to re-check after a cluster OTA).
 */
class MainActivity : AppCompatActivity(), NtorqGatt.Listener {

    // Palette
    private val bg = Color.parseColor("#0B0F14")
    private val card = Color.parseColor("#151B23")
    private val stroke = Color.parseColor("#232C38")
    private val fg = Color.parseColor("#F2F5F8")
    private val muted = Color.parseColor("#8A97A6")
    private val accent = Color.parseColor("#2ED3B7")
    private val amber = Color.parseColor("#FFB547")
    private val green = Color.parseColor("#3DDC84")

    // Views
    private lateinit var pill: TextView
    private lateinit var engineTitle: TextView
    private lateinit var engineLine: TextView
    private lateinit var connectBtn: TextView
    private lateinit var statusView: TextView
    private lateinit var devBox: LinearLayout
    private lateinit var devToggle: TextView
    private lateinit var mapTestBtn: TextView

    private var gatt: NtorqGatt? = null
    private var scanning = false
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? by lazy {
        (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants.values.all { it }) startScan() else toast("Bluetooth permission is needed to reach the scooter")
        }
    private val mapPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) toggleMirrorTest() else toast("Android needs location permission to join the cluster's Wi-Fi")
        }
    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        ObdLink.init(this)
        setContentView(buildUi())
        status("Turn the scooter on, then tap Connect.")
        Scooter.gatt?.let {
            gatt = it
            it.listener = this
            status("Connected — link kept alive in the background.")
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        main.post(ticker)
    }

    override fun onPause() {
        main.removeCallbacks(ticker)
        super.onPause()
    }

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, 1000)
        }
    }

    // ---------------------------------------------------------------- UI build

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null) setStroke(dp(1), strokeColor)
    }

    private fun text(sizeSp: Float, color: Int, bold: Boolean = false, s: String = "") = TextView(this).apply {
        text = s
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun label(s: String) = text(11f, muted, true, s.uppercase()).apply { letterSpacing = 0.18f }

    private fun cardBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(card, 20, stroke)
        setPadding(dp(20), dp(18), dp(20), dp(18))
    }

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(top) }

    private fun button(s: String, fill: Int, textColor: Int, onClick: () -> Unit) = TextView(this).apply {
        text = s
        textSize = 16f
        gravity = Gravity.CENTER
        setTextColor(textColor)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), rounded(fill, 16), null)
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(32))
        }

        // Header
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(label("Ntorq 150 TFT"))
        titles.addView(text(26f, fg, true, "Ride Companion"))
        header.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        pill = text(13f, fg, true).apply { setPadding(dp(12), dp(6), dp(14), dp(6)) }
        header.addView(pill)
        col.addView(header)

        // Engine (OBD adapter)
        val eng = cardBox().apply {
            isClickable = true
            setOnClickListener { startActivity(Intent(this@MainActivity, EngineActivity::class.java)) }
        }
        eng.addView(label("Engine"))
        engineTitle = text(20f, fg, true, "")
        eng.addView(engineTitle, lp(6))
        engineLine = text(13f, muted, false, "")
        eng.addView(engineLine, lp(4))
        eng.addView(text(13f, accent, true, "Dashboard · health · history · report ›"), lp(12))
        col.addView(eng, lp(24))

        // Connect
        connectBtn = button("Connect to scooter", accent, bg) { onConnectClicked() }
        col.addView(connectBtn, lp(20))
        statusView = text(13f, muted, false).apply { gravity = Gravity.CENTER }
        col.addView(statusView, lp(10))

        // Developer tools
        devToggle = text(13f, muted, true, "Developer tools  ▾").apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(6))
            setOnClickListener {
                devBox.visibility = if (devBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                devToggle.text = if (devBox.visibility == View.VISIBLE) "Developer tools  ▴" else "Developer tools  ▾"
            }
        }
        col.addView(devToggle, lp(8))
        devBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        fun devBtn(name: String, fn: () -> Unit) =
            button(name, Color.parseColor("#1D2530"), fg, fn).apply { textSize = 13f; setPadding(dp(8), dp(12), dp(8), dp(12)) }
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        r.addView(devBtn("Export log", ::onExportClicked), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(devBtn("OBD test") { startObdTest() }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
        devBox.addView(r, lp(8))
        val m = cardBox()
        m.addView(label("Live map test"))
        m.addView(text(13f, muted, false,
            "Tries to put a live map on the cluster over its Wi-Fi. The current cluster software ignores it " +
                "(you only see the welcome screen). Run it again after any TVS software update — if a map " +
                "or a changed screen appears, export the log."), lp(6))
        mapTestBtn = devBtn("Run live map test") { startMapTest() }
        m.addView(mapTestBtn, lp(12))
        devBox.addView(m, lp(12))
        col.addView(devBox)

        return ScrollView(this).apply {
            setBackgroundColor(bg)
            isFillViewport = true
            addView(col)
        }
    }

    // ---------------------------------------------------------------- refresh

    private fun refresh() {
        val g = gatt
        val (pillText, pillColor) = when {
            g == null -> "Offline" to muted
            g.isLive -> "Connected" to green
            else -> "Connecting" to amber
        }
        pill.text = "●  $pillText"
        pill.setTextColor(pillColor)
        pill.background = rounded(Color.argb(40, Color.red(pillColor), Color.green(pillColor), Color.blue(pillColor)), 20)
        connectBtn.text = if (g == null) "Connect to scooter" else "Disconnect"
        connectBtn.background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33FFFFFF")),
            if (g == null) rounded(accent, 16) else rounded(card, 16, stroke), null,
        )
        connectBtn.setTextColor(if (g == null) bg else fg)
        mapTestBtn.text = if (MirrorTest.running) "Stop live map test" else "Run live map test"

        val st = ObdLink.state
        val v = ObdLink.values
        engineTitle.setTextColor(fg)
        when {
            ObdLink.adapterAddress == null -> {
                engineTitle.text = "Add your OBD adapter"
                engineLine.text = "Live engine data, fault codes, mileage, ride history and reports"
            }
            st == ObdLink.State.LIVE -> {
                engineTitle.text = when {
                    ObdLink.mil -> "Check-engine light ON"
                    (ObdLink.stored + ObdLink.pending).isNotEmpty() -> "Fault codes stored"
                    else -> listOfNotNull(v[0x0C]?.let { "%,.0f rpm".format(it) }, v[0x5C]?.let { "%.0f °C oil".format(it) }).joinToString("  ·  ").ifBlank { "Live" }
                }
                if (ObdLink.mil) engineTitle.setTextColor(Color.parseColor("#FF6B6B"))
                engineLine.text = listOfNotNull(
                    ObdLink.kmPerLitre?.let { "%.0f kmpl now".format(it) },
                    v[0x42]?.let { "battery %.1f V".format(it) },
                    if (ObdLink.current != null) "ride %.1f km".format(ObdLink.tripKm) else null,
                ).joinToString("  ·  ")
            }
            else -> {
                engineTitle.text = ObdLink.adapterName ?: "OBD adapter"
                engineLine.text = ObdLink.state.label + if (ObdLink.detail.isNotBlank()) " · ${ObdLink.detail}" else ""
            }
        }
        val n = History.trips.size
        if (n > 0) engineLine.text = engineLine.text.toString() + "\n$n ride${if (n > 1) "s" else ""} recorded" +
            (History.odoKm?.let { " · odometer %,.1f km".format(it) } ?: "")
    }

    // ---------------------------------------------------------------- OBD test

    @SuppressLint("MissingPermission")
    private fun startObdTest() {
        if (ObdTest.running) { ObdTest.stop(); toast("OBD test stopped"); return }
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            toast("Allow Bluetooth access first (tap Connect once)"); return
        }
        val bonded = try { adapter?.bondedDevices?.toList() ?: emptyList() } catch (_: Exception) { emptyList() }
        // Classic (or dual-mode) devices, OBD-looking names first; the scooter itself left out.
        val list = bonded.filter { it.type != BluetoothDevice.DEVICE_TYPE_LE && !(it.name ?: "").startsWith("TVS") }
            .sortedByDescending { (it.name ?: "").contains("OBD", true) || (it.name ?: "").contains("ELM", true) || (it.name ?: "").contains("V-LINK", true) }
        if (list.isEmpty()) { toast("Pair the OBD adapter in Android Bluetooth settings first (PIN 1234)"); return }
        val names = list.map { "${it.name ?: "Unknown"}  (${it.address})" }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Choose the OBD adapter")
            .setItems(names) { _, i -> runObdTest(list[i]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun runObdTest(d: BluetoothDevice) {
        ObdLink.saveAdapter(d.address, d.name)
        if (ObdLink.busy) { ObdLink.stop(); main.postDelayed({ runObdTest(d) }, 1500); return }
        ObdTest.onStatus = { status(it) }
        ObdTest.onDone = { summary ->
            if (!isFinishing) android.app.AlertDialog.Builder(this)
                .setTitle("OBD test result")
                .setMessage(summary.ifBlank { "No result — see the log" })
                .setPositiveButton("OK", null)
                .setNeutralButton("Export log") { _, _ -> onExportClicked() }
                .show()
            if (gatt != null) ObdLink.start(this)
        }
        ObdTest.start(d)
        toast("OBD test running — keep the engine on, about 1–2 minutes")
    }

    // ---------------------------------------------------------------- live map test

    private fun startMapTest() {
        if (MirrorTest.running) { MirrorTest.stop("stopped by rider"); return }
        // Android only lets an app join a Wi-Fi network with location permission granted.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            mapPermLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION); return
        }
        toggleMirrorTest()
    }

    private fun toggleMirrorTest() {
        if (MirrorTest.running) { MirrorTest.stop("stopped by rider"); return }
        val g = gatt
        val ssid = g?.deviceName
        val f29 = g?.lastFrame29
        if (g == null || ssid == null) { toast("Connect to the scooter first"); return }
        if (f29 == null) { toast("Waiting for the cluster's Wi-Fi details — try again in a few seconds"); return }
        val pwd = MirrorProtocol.wifiPassword(f29)
        MirrorTest.onStatus = { status(it) }
        // Open the cluster's own navigation screen over Bluetooth first, so the
        // "show map" signal arrives while nav is active (as on TVS's map-mirroring bikes).
        val t0 = System.currentTimeMillis()
        FrameLog.add("MIRROR", "opening cluster nav screen over BLE first (STRAIGHT 100 m)")
        g.navStart()
        val keep = object : Runnable {
            override fun run() {
                if (!MirrorTest.running && System.currentTimeMillis() - t0 > 15000) { g.navStop(); FrameLog.add("MIRROR", "closed cluster nav screen"); return }
                g.navPushControl("MAP TEST", 100, 5, 1000, STRAIGHT_PICTO)
                main.postDelayed(this, 1000)
            }
        }
        main.postDelayed(keep, 4300)
        main.postDelayed({ MirrorTest.start(this, ssid, pwd) }, 6000)
        toast("Live map test started — watch the cluster")
    }

    // ---------------------------------------------------------------- connect

    private fun onConnectClicked() {
        val a = adapter
        if (a == null || !a.isEnabled) {
            toast("Turn on Bluetooth first")
            return
        }
        if (gatt != null) {
            gatt?.disconnect()
            gatt = null
            Scooter.gatt = null
            ObdLink.stop()
            RideService.stop(this)
            status("Disconnected.")
            refresh()
            return
        }
        val needed = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) permLauncher.launch(needed.toTypedArray()) else startScan()
    }

    private fun requiredPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: run { toast("No Bluetooth LE scanner"); return }
        if (scanning) return
        scanning = true
        status("Looking for your scooter…")
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        main.postDelayed({
            if (scanning) {
                scanning = false
                scanner.stopScan(scanCallback)
                if (gatt == null) status("Scooter not found. Is it switched on and nearby?")
            }
        }, 12000)
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device
            val name = try { dev.name } catch (e: SecurityException) { null } ?: return
            if (!name.uppercase().startsWith("TVS")) return
            scanning = false
            adapter?.bluetoothLeScanner?.stopScan(this)
            status("Found $name — connecting…")
            connect(dev)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            status("Scan failed (code $errorCode)")
        }
    }

    private fun connect(dev: BluetoothDevice) {
        gatt = NtorqGatt(applicationContext, this).also { it.connect(dev) }
        Scooter.gatt = gatt
        RideService.start(this)
        ObdLink.start(this)          // engine data on every ride, if an adapter was chosen
        refresh()
    }

    // ---------------------------------------------------------------- listener

    override fun onStatus(text: String) {
        status(text)
        refresh()
    }

    private val lastRx = HashMap<Int, Pair<String, Long>>()

    override fun onFrame(frame: NtorqCodec.Frame, rawHex: String) {
        // The cluster streams ~10 frames/s; log a frame type only when it changes
        // (or every 5 s) so a long ride still fits in the exported log.
        val now = System.currentTimeMillis()
        val prev = lastRx[frame.id]
        if (prev != null && prev.first == rawHex && now - prev.second < 5000) return
        lastRx[frame.id] = rawHex to now
        FrameLog.add("RX", "5A%02X  %s".format(frame.id, rawHex))
    }

    private fun status(text: String) {
        statusView.text = text
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- dev tools

    private fun onExportClicked() {
        try { startActivity(FrameLog.exportIntent(this)) } catch (e: Exception) { toast("Export failed: ${e.message}") }
    }

    override fun onDestroy() {
        // Keep the link alive (RideService) so engine data keeps recording; just
        // detach this screen. Use Disconnect to end the session.
        gatt?.listener = null
        super.onDestroy()
    }

    private companion object {
        /** Cluster pictogram for "straight ahead" (official app's table: mmi 7 → 0x57). */
        const val STRAIGHT_PICTO = 87
    }
}
