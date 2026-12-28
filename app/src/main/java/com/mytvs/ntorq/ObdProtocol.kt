package com.mytvs.ntorq

/**
 * ELM327 / OBD-II helpers (pure Kotlin, unit-tested): read-only request whitelist,
 * response parsing, standard mode-01 PID decoding, fault-code (DTC) decoding and VIN.
 */
object ObdProtocol {

    /**
     * Only these OBD requests may ever be sent: reading live data (01), freeze frame (02),
     * stored / pending / permanent fault codes (03 / 07 / 0A) and vehicle info (09).
     * Mode 04 (clear codes) and every other mode are refused. AT lines configure the
     * adapter itself, never the scooter.
     */
    fun isAllowed(cmd: String): Boolean {
        val c = cmd.trim().uppercase().replace(" ", "")
        if (c.startsWith("AT")) return true
        if (!c.matches(Regex("[0-9A-F]+"))) return false
        return c.take(2) in setOf("01", "02", "03", "07", "09", "0A")
    }

    /** Clean an ELM reply: drop echo, prompt, "SEARCHING...", blank lines. */
    fun lines(raw: String, cmd: String? = null): List<String> =
        raw.replace("\r", "\n").split("\n")
            .map { it.trim().trimEnd('>').trim() }
            .filter { it.isNotEmpty() && !it.startsWith("SEARCHING") && it != ">" }
            .filter { cmd == null || it.replace(" ", "") != cmd.replace(" ", "") }

    private val ERRORS = listOf("NO DATA", "UNABLE TO CONNECT", "BUS INIT", "ERROR", "STOPPED", "?", "CAN ERROR",
        "BUS BUSY", "FB ERROR", "DATA ERROR", "BUFFER FULL", "LV RESET", "ACT ALERT")

    fun isError(raw: String): Boolean {
        val l = lines(raw)
        return l.isEmpty() || l.all { line -> ERRORS.any { line.uppercase().contains(it) } }
    }

    /** All hex bytes of a reply, frame-index prefixes like "0:" removed (CAN multi-frame). */
    fun bytes(raw: String, cmd: String? = null): List<Int> {
        val out = ArrayList<Int>()
        for (line in lines(raw, cmd)) {
            if (ERRORS.any { line.uppercase().contains(it) }) continue
            var l = line
            val m = Regex("""^[0-9A-F]:\s*""").find(l)
            if (m != null) l = l.substring(m.range.last + 1)
            else if (Regex("""^[0-9A-F]{3}$""").matches(l.trim())) continue    // CAN length line "014"
            val toks = l.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val hex = if (toks.size == 1 && toks[0].length > 2 && toks[0].length % 2 == 0)
                toks[0].chunked(2) else toks
            for (t in hex) t.toIntOrNull(16)?.takeIf { t.length == 2 }?.let { out.add(it) }
        }
        return out
    }

    /**
     * Data bytes answering mode-01 (or 02) PID [pid]: the bytes after "41 pid" in the
     * first ECU's answer.
     */
    fun pidData(raw: String, mode: Int, pid: Int): List<Int>? {
        val b = bytes(raw)
        for (i in 0 until b.size - 1) {
            if (b[i] == mode + 0x40 && b[i + 1] == pid) {
                val skip = if (mode == 2) 3 else 2          // mode 02 answers carry the frame number
                return b.drop(i + skip)
            }
        }
        return null
    }

    /** Supported-PID bitmap reply for 0100/0120/... → list of supported PIDs. */
    fun supported(base: Int, data: List<Int>): List<Int> {
        val out = ArrayList<Int>()
        for (i in 0 until minOf(4, data.size)) for (bit in 0 until 8)
            if (data[i] shr (7 - bit) and 1 == 1) out.add(base + i * 8 + bit + 1)
        return out
    }

    data class PidInfo(val name: String, val unit: String, val decode: (List<Int>) -> Double?)

    private fun a(d: List<Int>) = d.getOrNull(0)?.toDouble()
    private fun ab(d: List<Int>) = if (d.size >= 2) (d[0] * 256 + d[1]).toDouble() else null

    /** Standard SAE J1979 mode-01 PIDs worth showing on a scooter. */
    val PIDS: Map<Int, PidInfo> = mapOf(
        0x04 to PidInfo("Engine load", "%") { d -> a(d)?.times(100.0 / 255) },
        0x05 to PidInfo("Coolant / engine temp", "°C") { d -> a(d)?.minus(40) },
        0x06 to PidInfo("Short-term fuel trim", "%") { d -> a(d)?.let { it / 1.28 - 100 } },
        0x07 to PidInfo("Long-term fuel trim", "%") { d -> a(d)?.let { it / 1.28 - 100 } },
        0x0B to PidInfo("Intake pressure (MAP)", "kPa") { d -> a(d) },
        0x0C to PidInfo("Engine RPM", "rpm") { d -> ab(d)?.div(4) },
        0x0D to PidInfo("Speed", "km/h") { d -> a(d) },
        0x0E to PidInfo("Ignition advance", "°") { d -> a(d)?.let { it / 2 - 64 } },
        0x0F to PidInfo("Intake air temp", "°C") { d -> a(d)?.minus(40) },
        0x10 to PidInfo("Air flow (MAF)", "g/s") { d -> ab(d)?.div(100) },
        0x11 to PidInfo("Throttle position", "%") { d -> a(d)?.times(100.0 / 255) },
        0x14 to PidInfo("O2 sensor 1 voltage", "V") { d -> a(d)?.div(200) },
        0x1C to PidInfo("OBD standard", "") { d -> a(d) },
        0x1F to PidInfo("Engine run time", "s") { d -> ab(d) },
        0x21 to PidInfo("Distance with MIL on", "km") { d -> ab(d) },
        0x2F to PidInfo("Fuel level", "%") { d -> a(d)?.times(100.0 / 255) },
        0x30 to PidInfo("Warm-ups since codes cleared", "") { d -> a(d) },
        0x31 to PidInfo("Distance since codes cleared", "km") { d -> ab(d) },
        0x33 to PidInfo("Barometric pressure", "kPa") { d -> a(d) },
        0x42 to PidInfo("ECU voltage", "V") { d -> ab(d)?.div(1000) },
        0x43 to PidInfo("Absolute load", "%") { d -> ab(d)?.times(100.0 / 255) },
        0x44 to PidInfo("Commanded air-fuel ratio", "λ") { d -> ab(d)?.times(2.0 / 65536) },
        0x45 to PidInfo("Relative throttle", "%") { d -> a(d)?.times(100.0 / 255) },
        0x46 to PidInfo("Ambient air temp", "°C") { d -> a(d)?.minus(40) },
        0x49 to PidInfo("Accelerator pedal/grip D", "%") { d -> a(d)?.times(100.0 / 255) },
        0x4D to PidInfo("Time with MIL on", "min") { d -> ab(d) },
        0x4E to PidInfo("Time since codes cleared", "min") { d -> ab(d) },
        0x51 to PidInfo("Fuel type", "") { d -> a(d) },
        0x5C to PidInfo("Engine oil temp", "°C") { d -> a(d)?.minus(40) },
        0x5E to PidInfo("Fuel rate", "L/h") { d -> ab(d)?.div(20) },
        0xA6 to PidInfo("Odometer", "km") { d -> if (d.size >= 4) ((d[0].toLong() shl 24) + (d[1] shl 16) + (d[2] shl 8) + d[3]) / 10.0 else null },
    )

    fun describe(pid: Int, data: List<Int>?): String {
        val info = PIDS[pid]
        val hex = data?.take(8)?.joinToString(" ") { "%02X".format(it) } ?: "—"
        if (info == null || data == null) return "PID %02X: %s".format(pid, hex)
        val v = runCatching { info.decode(data) }.getOrNull()
        val shown = v?.let { if (it == Math.floor(it) && Math.abs(it) < 1e7) "%.0f".format(it) else "%.2f".format(it) } ?: "?"
        return "PID %02X %s = %s %s  [%s]".format(pid, info.name, shown, info.unit, hex).trimEnd()
    }

    /** Data length of each mode-01 PID we poll (needed to split multi-PID answers). */
    val PID_LEN: Map<Int, Int> = mapOf(
        0x01 to 4, 0x04 to 1, 0x05 to 1, 0x06 to 1, 0x07 to 1, 0x0B to 1, 0x0C to 2, 0x0D to 1, 0x0E to 1,
        0x0F to 1, 0x10 to 2, 0x11 to 1, 0x14 to 2, 0x1C to 1, 0x1F to 2, 0x21 to 2, 0x2F to 1, 0x30 to 1,
        0x31 to 2, 0x33 to 1, 0x42 to 2, 0x43 to 2, 0x44 to 2, 0x45 to 1, 0x46 to 1, 0x49 to 1, 0x4D to 2,
        0x4E to 2, 0x51 to 1, 0x5C to 1, 0x5D to 2, 0x5E to 2,
    )

    /**
     * Splits PIDs into requests whose answer fits one CAN frame (7 bytes: 0x41 + pid/data pairs),
     * because cheap ELM327 clones and some ECUs drop multi-frame multi-PID answers.
     */
    fun singleFrameGroups(pids: List<Int>): List<List<Int>> {
        val out = ArrayList<List<Int>>()
        var cur = ArrayList<Int>(); var used = 1
        for (p in pids) {
            val need = 1 + (PID_LEN[p] ?: 4)
            if (cur.isNotEmpty() && used + need > 7) { out.add(cur); cur = ArrayList(); used = 1 }
            cur.add(p); used += need
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    /** Answer to a multi-PID request like 010C0D11 → PID → data bytes. */
    fun multiPid(raw: String, asked: List<Int>): Map<Int, List<Int>> {
        if (isError(raw)) return emptyMap()
        val b = bytes(raw)
        val out = LinkedHashMap<Int, List<Int>>()
        var i = b.indexOf(0x41)
        if (i < 0) return out
        i++
        while (i < b.size) {
            if (b[i] == 0x41) { i++; continue }               // a second ECU / frame repeating the mode byte
            val pid = b[i]
            val len = PID_LEN[pid] ?: break
            if (pid !in asked) break
            if (i + 1 + len > b.size) break
            out[pid] = b.subList(i + 1, i + 1 + len)
            i += 1 + len
        }
        return out
    }

    /** 0101 → (monitor name, complete?) for the monitors this engine supports (petrol layout). */
    fun readiness(d: List<Int>?): List<Pair<String, Boolean>> {
        if (d == null || d.size < 4) return emptyList()
        val out = ArrayList<Pair<String, Boolean>>()
        val b = d[1]; val c = d[2]; val dd = d[3]
        listOf("Misfire", "Fuel system", "Components").forEachIndexed { i, n ->
            if (b shr i and 1 == 1) out.add(n to (b shr (i + 4) and 1 == 0))
        }
        listOf("Catalyst", "Heated catalyst", "Evaporative system", "Secondary air", "A/C", "O2 sensor", "O2 sensor heater", "EGR")
            .forEachIndexed { i, n -> if (c shr i and 1 == 1) out.add(n to (dd shr i and 1 == 0)) }
        return out
    }

    /** 0101: MIL on?, number of stored codes. */
    fun milStatus(data: List<Int>?): Pair<Boolean, Int>? =
        data?.getOrNull(0)?.let { (it and 0x80 != 0) to (it and 0x7F) }

    /** Two bytes → "P0123" style code. */
    fun dtc(b1: Int, b2: Int): String {
        val letter = "PCBU"[b1 shr 6]
        return "%c%d%X%02X".format(letter, (b1 shr 4) and 3, b1 and 0xF, b2)
    }

    /**
     * Mode 03 / 07 / 0A reply → codes. Handles both CAN ("43 02 01 23 04 56", count byte)
     * and K-line ("43 01 23 04 56 00 00", no count, zero padding) layouts.
     */
    fun dtcs(raw: String, mode: Int): List<String> {
        val resp = mode + 0x40
        val ls = lines(raw).filter { line -> ERRORS.none { line.uppercase().contains(it) } }
        val multiFrame = ls.any { Regex("""^[0-9A-F]:""").containsMatchIn(it) }
        // CAN multi-frame answers are one message; otherwise each line is one answer.
        val groups = if (multiFrame) listOf(bytes(raw)) else ls.map { bytes(it) }
        val out = LinkedHashSet<String>()
        for (g in groups) {
            val idx = g.indexOf(resp)
            if (idx < 0) continue
            var rest = g.drop(idx + 1)
            if (rest.size % 2 == 1) rest = rest.drop(1)          // CAN: leading count byte
            for (k in 0 until rest.size - 1 step 2) {
                if (rest[k] == 0 && rest[k + 1] == 0) continue
                out.add(dtc(rest[k], rest[k + 1]))
            }
        }
        return out.toList()
    }

    /** Mode 09 PID 02 reply → VIN (17 printable characters), if present. */
    fun vin(raw: String): String? = ascii(raw, 0x02)?.takeLast(17)?.takeIf { it.length == 17 }

    /** Mode 09 text answers (VIN 02, calibration 04, ECU name 0A) → ASCII. */
    fun ascii(raw: String, pid: Int): String? {
        val b = bytes(raw)
        val sb = StringBuilder()
        var i = 0
        while (i < b.size) {
            if (i + 1 < b.size && b[i] == 0x49 && b[i + 1] == pid) { i += 2; if (i < b.size && b[i] in 1..5) i++; continue }  // header + count/frame no.
            val c = b[i]
            if (c in 0x20..0x7E) sb.append(c.toChar())
            i++
        }
        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }

    /** Human description of ATDPN protocol numbers. */
    fun protocolName(n: String): String = when (n.trim().removePrefix("A")) {
        "1" -> "SAE J1850 PWM"; "2" -> "SAE J1850 VPW"; "3" -> "ISO 9141-2 (K-line)"
        "4" -> "ISO 14230-4 KWP2000, 5-baud init (K-line)"; "5" -> "ISO 14230-4 KWP2000, fast init (K-line)"
        "6" -> "ISO 15765-4 CAN 11-bit 500 kbit/s"; "7" -> "ISO 15765-4 CAN 29-bit 500 kbit/s"
        "8" -> "ISO 15765-4 CAN 11-bit 250 kbit/s"; "9" -> "ISO 15765-4 CAN 29-bit 250 kbit/s"
        "0" -> "automatic"; else -> "protocol $n"
    }
}
