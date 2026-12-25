package com.example.protocol

/**
 * The engine's own test results (service 06) and the values it stored when a fault occurred
 * (service 02). Both are read-only requests of the OBD standard.
 */
object EngineTestReader {

    data class Test(
        val monitor: Int,
        val test: Int,
        val value: Int,
        val min: Int,
        val max: Int,
        /** Unit and scaling id of the standard; from 0x80 the numbers are signed. */
        val scaling: Int
    ) {
        /** The control unit reports zeros until a test has run. */
        val notRun: Boolean get() = value == 0 && min == 0 && max == 0
        val passed: Boolean get() = value in min..max
        val name: String get() = MONITORS[monitor] ?: "Monitor %02X".format(monitor)
        val testName: String get() = when {
            monitor in 0xA1..0xA7 && test == 0x0B -> "Average of the last 10 trips"
            monitor in 0xA1..0xA7 && test == 0x0C -> "This or the last trip"
            else -> "Test %02X".format(test)
        }
    }

    data class FrozenValue(val label: String, val text: String)

    data class Report(
        val atMs: Long,
        val answered: Boolean,
        val tests: List<Test>,
        val frozenCode: String?,
        val frozen: List<FrozenValue>
    )

    private val MONITORS = mapOf(
        0x01 to "Oxygen sensor 1", 0x02 to "Oxygen sensor 2", 0x03 to "Oxygen sensor 3",
        0x21 to "Catalyst", 0x31 to "EGR", 0x35 to "Valve timing",
        0x39 to "Tank system, fuel cap", 0x3A to "Tank system, large leak", 0x3B to "Tank system, small leak",
        0x3C to "Tank system, very small leak", 0x3D to "Tank purge flow",
        0x41 to "Oxygen sensor 1 heater", 0x42 to "Oxygen sensor 2 heater", 0x43 to "Oxygen sensor 3 heater",
        0x61 to "Heated catalyst", 0x71 to "Secondary air", 0x81 to "Fuel system", 0x85 to "Boost pressure",
        0xA1 to "Misfire, all cylinders", 0xA2 to "Misfire, cylinder 1", 0xA3 to "Misfire, cylinder 2",
        0xA4 to "Misfire, cylinder 3", 0xA5 to "Misfire, cylinder 4", 0xB2 to "Particulate filter"
    )

    private class Frozen(val pid: Int, val label: String, val size: Int, val text: (Int) -> String)

    private fun f(pattern: String, v: Double) = String.format(java.util.Locale.US, pattern, v)

    private val FROZEN = listOf(
        Frozen(0x0C, "Engine speed", 2) { f("%.0f rpm", it / 4.0) },
        Frozen(0x0D, "Speed", 1) { "$it km/h" },
        Frozen(0x04, "Engine load", 1) { f("%.0f %%", it * 100 / 255.0) },
        Frozen(0x05, "Coolant", 1) { "${it - 40} \u00B0C" },
        Frozen(0x0F, "Intake air", 1) { "${it - 40} \u00B0C" },
        Frozen(0x0B, "Intake pressure", 1) { "$it kPa" },
        Frozen(0x11, "Throttle", 1) { f("%.0f %%", it * 100 / 255.0) },
        Frozen(0x06, "Short fuel trim", 1) { f("%+.1f %%", (it - 128) * 100 / 128.0) },
        Frozen(0x07, "Long fuel trim", 1) { f("%+.1f %%", (it - 128) * 100 / 128.0) },
        Frozen(0x42, "Voltage", 2) { f("%.1f V", it / 1000.0) },
        Frozen(0x1F, "Time since start", 2) { "$it s" }
    )

    private suspend fun answer(ask: suspend (String) -> List<String>, command: String, service: Int): List<Int>? {
        repeat(2) {
            val messages = IsoTpParser.reassembleLines(ask(command)).filter { it.canId == null || it.canId == "7E8" }
            messages.firstOrNull { it.reconstructedBytes.firstOrNull() == service && it.isComplete && !it.isMalformed }
                ?.let { return it.reconstructedBytes }
            if (messages.any { it.reconstructedBytes.firstOrNull() == 0x7F }) return null
        }
        return null
    }

    /** [ask] sends one request to the engine and returns the adapter's answer lines. */
    suspend fun read(nowMs: Long, ask: suspend (command: String) -> List<String>): Report {
        val monitors = mutableListOf<Int>()
        var answered = false
        var base: Int? = 0
        while (base != null && base <= 0xE0) {
            val b = answer(ask, "06%02X".format(base), 0x46)
            if (b == null || b.size < 6 || b[1] != base) break
            answered = true
            val from = base
            val listed = (0 until 32).filter { (b[2 + it / 8] shr (7 - it % 8)) and 1 == 1 }.map { from + it + 1 }
            monitors += listed.filter { it % 0x20 != 0 }
            base = (from + 0x20).takeIf { it in listed }
        }
        val tests = monitors.flatMap { m -> answer(ask, "06%02X".format(m), 0x46)?.let(::parseTests).orEmpty() }

        val cause = answer(ask, "020200", 0x42)
        val code = cause?.takeIf { it.size >= 5 && it[1] == 0x02 }?.let { DtcDecoder.decodeDtcHex("%02X%02X".format(it[3], it[4])) }
        val frozen = if (code == null) emptyList() else FROZEN.mapNotNull { v ->
            val b = answer(ask, "02%02X00".format(v.pid), 0x42)?.takeIf { it.size >= 3 + v.size && it[1] == v.pid } ?: return@mapNotNull null
            FrozenValue(v.label, v.text(if (v.size == 2) b[3] * 256 + b[4] else b[3]))
        }
        return Report(nowMs, answered || cause != null, tests, code, frozen)
    }

    /** 46, then nine bytes per test: monitor, test, scaling, value, minimum, maximum. */
    internal fun parseTests(b: List<Int>): List<Test> = b.drop(1).chunked(9).filter { it.size == 9 }.map { t ->
        fun number(i: Int): Int {
            val n = t[i] * 256 + t[i + 1]
            return if (t[2] >= 0x80 && n >= 0x8000) n - 0x10000 else n
        }
        Test(t[0], t[1], number(3), number(5), number(7), t[2])
    }
}
