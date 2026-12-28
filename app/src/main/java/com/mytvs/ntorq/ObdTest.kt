package com.mytvs.ntorq

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Handler
import android.os.Looper
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * OBD test (read-only): connect to a paired ELM327 adapter over classic Bluetooth
 * (serial port profile), find the scooter's diagnostic protocol, and log everything
 * the engine computer reports — supported live readings, fault codes, freeze frame,
 * readiness, VIN — plus a 20 s live sample. Every OBD request goes through
 * ObdProtocol.isAllowed, so codes are never cleared and nothing is changed.
 */
object ObdTest {
    private val SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val main = Handler(Looper.getMainLooper())

    @Volatile var running = false
        private set
    var onStatus: ((String) -> Unit)? = null
    var onDone: ((String) -> Unit)? = null

    private var sock: BluetoothSocket? = null
    private var inp: InputStream? = null
    private var out: OutputStream? = null

    private fun log(s: String) = FrameLog.add("OBD", s)
    private fun status(s: String) { log(s); main.post { onStatus?.invoke(s) } }

    fun stop() {
        running = false
        try { sock?.close() } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    fun start(device: BluetoothDevice) {
        if (running) return
        running = true
        thread(name = "obd-test") {
            val summary = StringBuilder()
            try {
                status("Connecting to ${device.name ?: device.address}…")
                connect(device)
                status("Connected — setting up the adapter")
                run(summary)
            } catch (e: Exception) {
                status("OBD test failed: ${e.javaClass.simpleName}: ${e.message}")
                summary.append("Failed: ${e.message}\n")
            } finally {
                try { sock?.close() } catch (_: Exception) {}
                sock = null
                running = false
                val s = summary.toString().trim()
                log("---- summary ----\n$s")
                main.post { onDone?.invoke(s) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connect(d: BluetoothDevice) {
        val attempts = listOf<Pair<String, () -> BluetoothSocket>>(
            "secure SPP" to { d.createRfcommSocketToServiceRecord(SPP) },
            "insecure SPP" to { d.createInsecureRfcommSocketToServiceRecord(SPP) },
            "channel 1" to { d.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(d, 1) as BluetoothSocket },
        )
        var last: Exception? = null
        for ((name, make) in attempts) {
            try {
                val s = make()
                s.connect()
                sock = s; inp = s.inputStream; out = s.outputStream
                log("connected via $name")
                return
            } catch (e: Exception) {
                last = e
                log("connect via $name failed: ${e.message}")
                Thread.sleep(400)
            }
        }
        throw last ?: IllegalStateException("could not connect")
    }

    /** Send one line and read until the ELM '>' prompt (or timeout). */
    private fun cmd(c: String, timeoutMs: Long = 3000): String {
        require(ObdProtocol.isAllowed(c)) { "blocked request $c" }
        val o = out ?: throw IllegalStateException("not connected")
        val i = inp ?: throw IllegalStateException("not connected")
        while (i.available() > 0) i.read()            // drop stale bytes
        o.write((c + "\r").toByteArray()); o.flush()
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end && running) {
            if (i.available() > 0) {
                val ch = i.read()
                if (ch < 0) break
                if (ch == '>'.code) break
                sb.append(ch.toChar())
            } else Thread.sleep(5)
        }
        val r = sb.toString()
        log("> $c  →  ${r.replace("\r", " | ").replace("\n", " ").trim()}")
        return r
    }

    private fun run(summary: StringBuilder) {
        // --- adapter setup
        cmd("ATZ", 4000); Thread.sleep(800)
        val ver = ObdProtocol.lines(cmd("ATI"), "ATI").joinToString(" ")
        cmd("ATE0"); cmd("ATL0"); cmd("ATS1"); cmd("ATH0"); cmd("ATAT1")
        val volts = ObdProtocol.lines(cmd("ATRV"), "ATRV").joinToString(" ")
        summary.append("Adapter: $ver · battery $volts\n")
        status("Adapter $ver, battery $volts — searching for the scooter's protocol…")

        // --- protocol search: automatic first, then the ones two-wheelers use
        var proto: String? = null
        val tries = listOf(
            "0" to emptyList(),
            "5" to emptyList(),                                   // KWP2000 fast init (common on bikes)
            "5" to listOf("ATSH8111F1"),                          // … ECU address 11
            "5" to listOf("ATSH8112F1"),                          // … ECU address 12
            "4" to emptyList(),                                   // KWP2000 5-baud init
            "3" to emptyList(),                                   // ISO 9141-2
            "6" to emptyList(), "8" to emptyList(), "7" to emptyList(), "9" to emptyList(),
        )
        for ((p, extra) in tries) {
            if (!running) return
            cmd("ATSP$p")
            extra.forEach { cmd(it) }
            val r = cmd("0100", 12000)
            if (!ObdProtocol.isError(r) && ObdProtocol.pidData(r, 1, 0) != null) {
                val dpn = ObdProtocol.lines(cmd("ATDPN"), "ATDPN").joinToString("")
                proto = ObdProtocol.protocolName(dpn) + (if (extra.isNotEmpty()) " (${extra.joinToString()})" else "")
                break
            }
            cmd("ATPC")                                            // close protocol before the next try
        }
        if (proto == null) {
            summary.append("The scooter did not answer on any OBD protocol.\n" +
                "Check: ignition ON / engine running, cable fully in the diagnostic socket, adapter LED.\n")
            status("No answer from the scooter on any protocol")
            return
        }
        summary.append("Protocol: $proto\n")
        status("Scooter answers on $proto — reading supported data…")

        // --- supported PIDs
        val supported = ArrayList<Int>()
        var base = 0
        while (base <= 0xC0 && running) {
            val d = ObdProtocol.pidData(cmd("01%02X".format(base), 4000), 1, base) ?: break
            val s = ObdProtocol.supported(base, d)
            supported.addAll(s)
            if ((base + 0x20) !in s) break
            base += 0x20
        }
        val readable = supported.filter { it % 0x20 != 0 }
        log("supported mode-01 PIDs: " + readable.joinToString(" ") { "%02X".format(it) })
        summary.append("Live readings supported (${readable.size}): " +
            readable.joinToString(", ") { ObdProtocol.PIDS[it]?.name ?: "PID %02X".format(it) } + "\n")

        // --- one sample of every supported PID
        val values = StringBuilder()
        for (p in readable) {
            if (!running) return
            val d = ObdProtocol.pidData(cmd("01%02X".format(p), 2500), 1, p)
            val line = ObdProtocol.describe(p, d)
            log(line)
            if (ObdProtocol.PIDS.containsKey(p) && d != null) values.append("  ").append(line.substringBefore("  [")).append("\n")
        }
        if (values.isNotEmpty()) summary.append("Values now:\n").append(values)

        // --- MIL / fault codes
        if (0x01 in readable) {
            ObdProtocol.milStatus(ObdProtocol.pidData(cmd("0101"), 1, 1))?.let { (mil, n) ->
                summary.append("Check-engine light: ${if (mil) "ON" else "off"} · stored codes reported: $n\n")
            }
        }
        for ((mode, name) in listOf(0x03 to "Stored", 0x07 to "Pending", 0x0A to "Permanent")) {
            if (!running) return
            val r = cmd("%02X".format(mode), 5000)
            val codes = if (ObdProtocol.isError(r)) null else ObdProtocol.dtcs(r, mode)
            summary.append("$name fault codes: ${codes?.ifEmpty { listOf("none") }?.joinToString() ?: "not supported"}\n")
        }
        if (0x02 in readable) {
            val ff = ObdProtocol.dtcs(cmd("020200", 4000).replace("42 02 00", "43"), 3)
            if (ff.isNotEmpty()) summary.append("Freeze frame was stored for: ${ff.joinToString()}\n")
        }

        // --- vehicle info (mode 09)
        val m9 = ObdProtocol.pidData(cmd("0900", 4000), 9, 0)?.let { ObdProtocol.supported(0, it) } ?: emptyList()
        log("supported mode-09 PIDs: " + m9.joinToString(" ") { "%02X".format(it) })
        if (2 in m9) ObdProtocol.vin(cmd("0902", 6000))?.let { summary.append("VIN: $it\n") }
        if (4 in m9) ObdProtocol.ascii(cmd("0904", 6000), 4)?.let { summary.append("Calibration ID: $it\n") }
        if (0x0A in m9) ObdProtocol.ascii(cmd("090A", 6000), 0x0A)?.let { summary.append("ECU name: $it\n") }

        // --- 20 s live sample of the dashboard readings
        val live = listOf(0x0C, 0x0D, 0x05, 0x11, 0x0B, 0x10, 0x0F, 0x42, 0x5E).filter { it in readable }
        if (live.isNotEmpty()) {
            status("Sampling live data for 20 s — rev gently if you like")
            val t0 = System.currentTimeMillis()
            var n = 0
            while (System.currentTimeMillis() - t0 < 20000 && running) {
                val sb = StringBuilder("live:")
                for (p in live) {
                    val d = ObdProtocol.pidData(cmd("01%02X".format(p), 1500), 1, p)
                    val v = d?.let { ObdProtocol.PIDS[p]?.decode?.invoke(it) }
                    sb.append(" %s=%s".format(ObdProtocol.PIDS[p]?.name ?: "%02X".format(p), v?.let { "%.1f".format(it) } ?: "?"))
                    n++
                }
                log(sb.toString())
            }
            val rate = n * 1000.0 / (System.currentTimeMillis() - t0)
            summary.append("Live speed: %.1f readings/second (%d values per screen refresh → about %.1f refreshes/s)\n"
                .format(rate, live.size, rate / live.size))
        }
        cmd("ATPC")
        status("OBD test finished")
    }
}
