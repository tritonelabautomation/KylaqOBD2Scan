package com.example.analysis

/** Plain words for live values. Every word is derived from the value; no value means "No data". */
object LiveStatus {

    /** Above this the engine counts as running (same limit as the automatic recording). */
    const val ENGINE_RUNNING_RPM = 200.0
    /** The 1.0 TSI is still warming up below this coolant temperature. */
    const val WARM_COOLANT_C = 70.0

    data class Word(val text: String, val warning: Boolean = false)

    private val NO_DATA = Word("No data")

    fun engineRunning(rpm: Double?): Boolean = rpm != null && rpm > ENGINE_RUNNING_RPM

    fun coolant(c: Double?, rpm: Double?, t: AlertRules.Thresholds): Word = when {
        c == null -> NO_DATA
        c >= t.coolantC -> Word("Hot", warning = true)
        c >= WARM_COOLANT_C -> Word("Normal")
        engineRunning(rpm) -> Word("Warming up")
        else -> Word("Cold")
    }

    fun rpm(rpm: Double?, t: AlertRules.Thresholds): Word = when {
        rpm == null -> NO_DATA
        rpm >= t.rpm -> Word("High", warning = true)
        engineRunning(rpm) -> Word("Running")
        else -> Word("Engine off")
    }

    fun voltage(v: Double?, rpm: Double?, t: AlertRules.Thresholds): Word = when {
        v == null -> NO_DATA
        v >= t.voltageHighV -> Word("High", warning = true)
        !engineRunning(rpm) -> Word("Engine off")
        v <= t.voltageLowV -> Word("Low", warning = true)
        else -> Word("OK")
    }
}
