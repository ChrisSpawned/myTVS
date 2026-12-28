package com.mytvs.ntorq

/**
 * Plain-English explanations for OBD-II fault codes (pure Kotlin).
 * Specific entries for the generic codes a small fuel-injected petrol engine can set;
 * anything else is described by its standard category. Causes are listed cheapest first.
 */
object DtcInfo {
    enum class Severity(val label: String) {
        HIGH("Stop and get it checked — riding on may damage the engine"),
        MEDIUM("Get it checked soon"),
        LOW("Check at the next service"),
    }

    data class Info(val code: String, val title: String, val severity: Severity, val causes: List<String>, val specific: Boolean)

    private data class E(val t: String, val s: Severity, val c: List<String>)

    private val SENSOR = listOf("Loose or corroded connector", "Damaged wiring", "Faulty sensor")
    private val TABLE: Map<String, E> = mapOf(
        "P0030" to E("O2 sensor heater circuit", Severity.LOW, listOf("Blown fuse or loose connector", "Damaged heater wiring", "Faulty O2 sensor")),
        "P0031" to E("O2 sensor heater circuit low", Severity.LOW, listOf("Loose connector", "Short in heater wiring", "Faulty O2 sensor")),
        "P0032" to E("O2 sensor heater circuit high", Severity.LOW, listOf("Wiring short to battery", "Faulty O2 sensor")),
        "P0105" to E("Intake pressure (MAP) sensor circuit", Severity.MEDIUM, SENSOR),
        "P0106" to E("Intake pressure (MAP) sensor range/performance", Severity.MEDIUM, listOf("Cracked or loose vacuum hose to the sensor", "Air leak in the intake", "Faulty MAP sensor")),
        "P0107" to E("Intake pressure (MAP) sensor low", Severity.MEDIUM, SENSOR),
        "P0108" to E("Intake pressure (MAP) sensor high", Severity.MEDIUM, listOf("Disconnected vacuum hose") + SENSOR),
        "P0110" to E("Intake air temperature sensor circuit", Severity.LOW, SENSOR),
        "P0112" to E("Intake air temperature sensor low", Severity.LOW, SENSOR),
        "P0113" to E("Intake air temperature sensor high", Severity.LOW, listOf("Unplugged sensor") + SENSOR),
        "P0115" to E("Engine temperature sensor circuit", Severity.MEDIUM, SENSOR),
        "P0116" to E("Engine temperature sensor range/performance", Severity.MEDIUM, listOf("Low engine oil level", "Faulty temperature sensor")),
        "P0117" to E("Engine temperature sensor low", Severity.MEDIUM, SENSOR),
        "P0118" to E("Engine temperature sensor high", Severity.MEDIUM, listOf("Unplugged sensor") + SENSOR),
        "P0120" to E("Throttle position sensor circuit", Severity.HIGH, SENSOR + "Throttle body needs reset after cleaning"),
        "P0121" to E("Throttle position sensor range/performance", Severity.HIGH, listOf("Dirty throttle body", "Sticking throttle cable", "Faulty throttle position sensor")),
        "P0122" to E("Throttle position sensor low", Severity.HIGH, SENSOR),
        "P0123" to E("Throttle position sensor high", Severity.HIGH, SENSOR),
        "P0130" to E("O2 sensor circuit", Severity.LOW, listOf("Exhaust leak before the sensor") + SENSOR),
        "P0131" to E("O2 sensor low voltage (lean)", Severity.MEDIUM, listOf("Exhaust leak", "Air leak in the intake", "Faulty O2 sensor")),
        "P0132" to E("O2 sensor high voltage (rich)", Severity.MEDIUM, listOf("Wiring short", "Leaking injector", "Faulty O2 sensor")),
        "P0133" to E("O2 sensor slow response", Severity.LOW, listOf("Exhaust leak", "Aged O2 sensor")),
        "P0134" to E("O2 sensor no activity", Severity.LOW, listOf("Unplugged sensor", "Heater not working", "Faulty O2 sensor")),
        "P0135" to E("O2 sensor heater circuit", Severity.LOW, listOf("Blown fuse or loose connector", "Faulty O2 sensor heater")),
        "P0171" to E("Fuel mixture too lean", Severity.MEDIUM, listOf("Air leak (loose intake clamp or cracked hose)", "Dirty or blocked fuel filter", "Weak fuel pump", "Clogged injector")),
        "P0172" to E("Fuel mixture too rich", Severity.MEDIUM, listOf("Very dirty air filter", "Leaking injector", "Faulty O2 or MAP sensor")),
        "P0201" to E("Fuel injector circuit", Severity.HIGH, listOf("Loose injector connector", "Damaged wiring", "Faulty injector")),
        "P0230" to E("Fuel pump circuit", Severity.HIGH, listOf("Blown fuse or relay", "Loose connector", "Faulty fuel pump")),
        "P0261" to E("Fuel injector circuit low", Severity.HIGH, listOf("Short in injector wiring", "Faulty injector")),
        "P0262" to E("Fuel injector circuit high", Severity.HIGH, listOf("Open injector wiring", "Faulty injector")),
        "P0300" to E("Engine misfire detected", Severity.HIGH, listOf("Worn spark plug", "Loose plug cap", "Water in fuel or bad fuel", "Clogged injector", "Faulty ignition coil")),
        "P0301" to E("Misfire in cylinder 1", Severity.HIGH, listOf("Worn spark plug", "Loose plug cap", "Faulty ignition coil", "Clogged injector")),
        "P0335" to E("Crankshaft position sensor circuit", Severity.HIGH, SENSOR),
        "P0336" to E("Crankshaft position sensor range/performance", Severity.HIGH, listOf("Debris on the sensor") + SENSOR),
        "P0351" to E("Ignition coil circuit", Severity.HIGH, listOf("Loose coil connector", "Damaged wiring", "Faulty ignition coil")),
        "P0420" to E("Catalytic converter efficiency low", Severity.LOW, listOf("Exhaust leak", "Aged O2 sensor", "Worn catalytic converter")),
        "P0441" to E("Evaporative (fuel vapour) purge flow", Severity.LOW, listOf("Loose or cracked purge hose", "Faulty purge valve")),
        "P0443" to E("Evaporative purge valve circuit", Severity.LOW, listOf("Loose connector", "Faulty purge valve")),
        "P0500" to E("Vehicle speed sensor", Severity.MEDIUM, SENSOR),
        "P0505" to E("Idle control system", Severity.MEDIUM, listOf("Dirty throttle body / idle passage", "Air leak", "Faulty idle control valve")),
        "P0506" to E("Idle speed lower than expected", Severity.LOW, listOf("Dirty throttle body", "Faulty idle control valve")),
        "P0507" to E("Idle speed higher than expected", Severity.LOW, listOf("Air leak", "Sticking throttle cable", "Faulty idle control valve")),
        "P0510" to E("Closed throttle position switch", Severity.MEDIUM, listOf("Sticking throttle cable", "Faulty throttle sensor")),
        "P0560" to E("System (battery) voltage", Severity.MEDIUM, listOf("Loose or corroded battery terminals", "Weak battery", "Faulty regulator/rectifier")),
        "P0562" to E("System voltage low", Severity.MEDIUM, listOf("Weak battery", "Loose battery terminal", "Faulty regulator/rectifier or charging coil")),
        "P0563" to E("System voltage high", Severity.HIGH, listOf("Faulty regulator/rectifier (can damage the battery and electronics)")),
        "P0601" to E("ECU memory error", Severity.HIGH, listOf("Battery was disconnected during an update", "Faulty ECU — needs a service centre")),
        "P0602" to E("ECU programming error", Severity.HIGH, listOf("ECU software needs re-flashing at a service centre")),
        "P0604" to E("ECU internal memory error", Severity.HIGH, listOf("Faulty ECU — needs a service centre")),
        "P0605" to E("ECU internal memory error", Severity.HIGH, listOf("Faulty ECU — needs a service centre")),
        "P0627" to E("Fuel pump control circuit", Severity.HIGH, listOf("Blown fuse or relay", "Loose connector", "Faulty fuel pump")),
        "P0650" to E("Check-engine lamp circuit", Severity.LOW, listOf("Cluster connector loose", "Wiring fault")),
    )

    private fun category(code: String): String {
        val sys = when (code.firstOrNull()) { 'P' -> "Engine"; 'C' -> "Chassis (e.g. ABS)"; 'B' -> "Body electrics"; 'U' -> "Network/communication"; else -> "Unknown" }
        if (code.length < 5) return sys
        // Second character 1 or 3 = manufacturer-defined; 0 and 2 = generic SAE codes.
        val maker = code[1] == '1' || code[1] == '3'
        if (code[0] == 'P') {
            val sub = when (code[2]) {
                '0', '1', '2' -> "fuel and air metering"
                '3' -> "ignition / misfire"
                '4' -> "emission controls"
                '5' -> "speed and idle control"
                '6' -> "ECU and its outputs"
                '7', '8', '9' -> "transmission"
                else -> "engine"
            }
            return "$sys — $sub" + if (maker) " (TVS-specific)" else ""
        }
        return sys + if (maker) " (TVS-specific)" else ""
    }

    fun explain(code: String): Info {
        val c = code.trim().uppercase()
        TABLE[c]?.let { return Info(c, it.t, it.s, it.c, true) }
        val sev = when {
            c.startsWith("P03") || c.startsWith("P06") -> Severity.HIGH
            c.startsWith("P04") -> Severity.LOW
            else -> Severity.MEDIUM
        }
        return Info(c, category(c), sev, listOf("Search the code, or ask the service centre to read it with TVS's tool"), false)
    }
}
