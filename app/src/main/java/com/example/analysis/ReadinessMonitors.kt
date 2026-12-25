package com.example.analysis

import com.example.protocol.IsoTpParser

/**
 * SAE J1979 I/M readiness monitors - the self-tests the ECU runs on its own emission systems,
 * and the one screen every inspection scan tool shows (owner gap analysis 2026-09-19: PUC /
 * pollution-certificate prep). PIDs 0141 (this drive cycle) and 0101 (since codes were cleared)
 * share the four-byte layout.
 *
 * Layout (J1979, petrol engine): byte A bit 7 = warning light on, bits 0-6 = number of stored codes.
 * Byte B: bits 0-2 = misfire / fuel system / components fitted, bits 4-6 = the same three NOT complete.
 * Byte C: one bit per other monitor that is fitted. Byte D: the same bits, set = NOT complete.
 * A monitor the car does not fit is excluded from the READY verdict.
 */
object ReadinessMonitors {

    data class Monitor(
        val name: String,
        /** Continuous monitors run all the time; non-continuous need a specific drive phase. */
        val continuous: Boolean,
        val supported: Boolean,
        val complete: Boolean
    )

    data class Status(
        val milOn: Boolean,
        val confirmedDtcCount: Int,
        val monitors: List<Monitor>
    ) {
        val supportedCount: Int get() = monitors.count { it.supported }

        /** Inspection verdict: every fitted monitor finished its test, MIL off. */
        val ready: Boolean get() = !milOn && monitors.none { it.supported && !it.complete }
    }

    private val CONTINUOUS = listOf("Misfire", "Fuel system", "Comprehensive components")
    private val OTHERS = listOf(
        "Catalyst", "Heated catalyst", "Evaporative system", "Secondary air",
        "Particulate filter / A/C refrigerant", "Oxygen sensor", "O2 sensor heater", "EGR / VVT"
    )

    fun decode(a: Int, b: Int, c: Int, d: Int): Status {
        fun bit(x: Int, i: Int) = (x shr i) and 1 == 1
        return Status(
            milOn = bit(a, 7),
            confirmedDtcCount = a and 0x7F,
            monitors = CONTINUOUS.mapIndexed { i, n -> Monitor(n, true, bit(b, i), !bit(b, i + 4)) } +
                OTHERS.mapIndexed { i, n -> Monitor(n, false, bit(c, i), !bit(d, i)) }
        )
    }

    /**
     * The adapter's answer lines (with or without address and spaces) -> Status for [pid] 0x41 or 0x01.
     * Null when there is no such answer (NO DATA, refused, another PID) - the UI then says so.
     */
    fun fromResponse(lines: List<String>, pid: Int): Status? {
        val b = IsoTpParser.reassembleLines(lines).map { it.reconstructedBytes }
            .firstOrNull { it.size >= 6 && it[0] == 0x41 && it[1] == pid } ?: return null
        return decode(b[2], b[3], b[4], b[5])
    }
}
