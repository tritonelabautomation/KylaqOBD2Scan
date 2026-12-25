package com.example.analysis

import com.example.data.FuelLogCodec

/**
 * Compares the litres pumped between two full tanks with the litres the app calculated over the same
 * kilometres. The result only corrects shown mileage; recorded values are never changed.
 */
object FullTankCheck {

    /** One recorded value: time, normalised PID, value. */
    data class Row(val tsMs: Long, val pid: String, val value: Double)

    enum class Verdict { USED, OVERFILLED, NOT_ENOUGH_RECORDED, IMPLAUSIBLE }

    data class Tank(
        val filledMs: Long,
        val fromKm: Double,
        val toKm: Double,
        val pumpL: Double,
        /** Kilometres of this tank that the app recorded together with the fuel rate. */
        val recordedKm: Double,
        val appL: Double,
        val verdict: Verdict
    ) {
        /** Pumped litres per calculated litre, for the recorded part of the distance. */
        val factor: Double? get() = if (appL > 0.0 && toKm > fromKm) pumpL * (recordedKm / (toKm - fromKm)) / appL else null
    }

    data class Result(val tanks: List<Tank>, val factor: Double?, val usedTanks: Int)

    /** At least this share of the distance must be recorded, or the comparison says nothing. */
    const val MIN_RECORDED = 0.95
    private const val MIN_PUMP_L = 5.0
    private val PLAUSIBLE = 0.7..1.4
    private const val FUEL_DENSITY_KG_L = 0.745
    private const val MAX_FUEL_GAP_MS = 15_000L
    private const val MAX_ODO_GAP_MS = 60_000L

    private data class Interval(val prevMs: Long, val filledMs: Long, val fromKm: Double, val toKm: Double, val litres: Double, val overfilled: Boolean)

    private fun intervals(entries: List<FuelLogCodec.FuelEntry>): List<Interval> {
        val out = mutableListOf<Interval>()
        var full: FuelLogCodec.FuelEntry? = null
        var litres = 0.0
        for (e in entries.filter { it.liters > 0.5 }.sortedBy { it.idMs }) {
            litres += e.liters
            val odo = e.odometerKm
            if (e.partial || odo == null) continue
            val from = full
            if (from != null && odo > from.odometerKm!!) {
                val over = e.overfilledAfterAutoCut == true || from.overfilledAfterAutoCut == true
                out += Interval(from.idMs, e.idMs, from.odometerKm, odo, litres, over)
            }
            full = e
            litres = 0.0
        }
        return out
    }

    /**
     * [tripRows] returns, one trip at a time, the odometer and fuel rate rows of every trip between two
     * times. Only the newest [maxTanks] tanks are compared.
     */
    suspend fun compare(
        entries: List<FuelLogCodec.FuelEntry>,
        maxTanks: Int = 6,
        tripRows: suspend (fromMs: Long, toMs: Long, each: (List<Row>) -> Unit) -> Unit
    ): Result {
        val tanks = intervals(entries).takeLast(maxTanks).map { i ->
            var km = 0.0
            var litres = 0.0
            tripRows(i.prevMs, i.filledMs) { rows ->
                val part = recorded(rows, i.fromKm, i.toKm)
                km += part.first
                litres += part.second
            }
            val tank = Tank(i.filledMs, i.fromKm, i.toKm, i.litres, km, litres, Verdict.USED)
            val f = tank.factor
            tank.copy(
                verdict = when {
                    i.overfilled -> Verdict.OVERFILLED
                    km < MIN_RECORDED * (i.toKm - i.fromKm) || i.litres < MIN_PUMP_L || f == null -> Verdict.NOT_ENOUGH_RECORDED
                    f !in PLAUSIBLE || km > 1.05 * (i.toKm - i.fromKm) -> Verdict.IMPLAUSIBLE
                    else -> Verdict.USED
                }
            )
        }
        val used = tanks.filter { it.verdict == Verdict.USED }.mapNotNull { it.factor }.takeLast(4).sorted()
        val median = when {
            used.isEmpty() -> null
            used.size % 2 == 1 -> used[used.size / 2]
            else -> (used[used.size / 2 - 1] + used[used.size / 2]) / 2.0
        }
        return Result(tanks, median, used.size)
    }

    /** Kilometres and litres of one trip between two odometer readings. */
    internal fun recorded(rows: List<Row>, fromKm: Double, toKm: Double): Pair<Double, Double> {
        val sorted = rows.sortedBy { it.tsMs }
        val ratePid = if (sorted.any { it.pid == "015E" }) "015E" else "019D"
        var odo: Double? = sorted.firstOrNull { it.pid == "01A6" }?.value
        var odoMs = 0L
        var km = 0.0
        var litres = 0.0
        var rateMs = 0L
        var rateLh: Double? = null
        for (r in sorted) {
            when (r.pid) {
                "01A6" -> {
                    val last = odo ?: r.value
                    if (r.value >= last) {
                        // A jump after a lost link was driven but not recorded, so it does not count.
                        if (odoMs > 0 && r.tsMs - odoMs <= MAX_ODO_GAP_MS) {
                            km += (minOf(r.value, toKm) - maxOf(last, fromKm)).coerceAtLeast(0.0)
                        }
                        odo = r.value
                        odoMs = r.tsMs
                    }
                }
                ratePid -> {
                    val at = odo
                    val rate = rateLh
                    if (rate != null && at != null && at >= fromKm && at < toKm) {
                        litres += rate * (r.tsMs - rateMs).coerceIn(0L, MAX_FUEL_GAP_MS) / 3_600_000.0
                    }
                    rateLh = if (ratePid == "015E") r.value else r.value * 3.6 / FUEL_DENSITY_KG_L
                    rateMs = r.tsMs
                }
            }
        }
        return km to litres
    }
}
