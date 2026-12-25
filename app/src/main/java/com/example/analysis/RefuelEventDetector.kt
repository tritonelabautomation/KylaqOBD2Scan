package com.example.analysis

/**
 * Event-driven refuel detection off the tank level PID (owner 2026-09-19: "create an event driven
 * mechanism to track since refueling ... you will see change in tank fuel level PID 012F %").
 *
 * The cluster has had a SINCE REFUEL tab all along; the app can now keep the same bookkeeping
 * itself, and - unlike the cluster - can close the loop against pump litres at the next logged
 * fill. Detection is deliberately event-driven, not polling: a refuel is a LEVEL RISE ACROSS A
 * STATIONARY WINDOW (or across a session gap), which is the one signature a sloshing tank cannot
 * fake. While moving, level rows only update the running stamp; rises of >= [DEFAULT_MIN_RISE_PCT]
 * points (~2 L in a 50 L tank) are only accepted between two stopped states, so driving wiggle -
 * measured at +/-1-2 points on the owner's 09-17 drive - can never emit an event.
 *
 * Pure Kotlin on purpose: the whole state machine is unit-testable without a device, and the
 * recovery path replays the same rows through it, so a recovered session detects its refuels too.
 */
class RefuelEventDetector(private val minRisePct: Double = DEFAULT_MIN_RISE_PCT) {

    data class Sample(val tsMs: Long, val pid: String, val value: Double?)

    data class Detected(
        val windowStartMs: Long,
        val windowEndMs: Long,
        val levelBeforePct: Double,
        val levelAfterPct: Double,
        val odoKm: Double?,
        val betweenSessions: Boolean
    ) {
        val risePct: Double get() = levelAfterPct - levelBeforePct
    }

    private var lastLevelPct: Double? = null
    private var lastOdoKm: Double? = null
    private var stationary = false
    private var windowStartMs: Long? = null
    private var windowEndMs: Long? = null
    private var windowBasePct: Double? = null
    private var windowMaxPct: Double? = null

    /** Feeds one decoded row. Returns an event exactly once, when a stationary window closes. */
    fun onSample(s: Sample): Detected? {
        val v = s.value ?: return null
        val pidKey = TripFuelSummary.normalizePidKey(s.pid)
        return when (pidKey) {
            PID_SPEED -> {
                val nowStationary = v < STOP_KMH
                val closed = if (stationary && !nowStationary) closeWindow(s.tsMs) else null
                if (nowStationary && !stationary) openWindow(s.tsMs)
                stationary = nowStationary
                closed
            }
            PID_RPM -> {
                // Engine-off gap at pump: no 010D samples, but RPM=0 proves stationary.
                // Owner 2026-09-23 receipt 38.54L: engine off 08:49-08:53, only RPM 0 then gap.
                val nowStationary = v < STOP_RPM
                val closed = if (stationary && !nowStationary) closeWindow(s.tsMs) else null
                if (nowStationary && !stationary) openWindow(s.tsMs)
                stationary = nowStationary
                closed
            }
            PID_LEVEL -> {
                lastLevelPct = v
                if (stationary) {
                    windowEndMs = s.tsMs
                    if (windowBasePct == null) windowBasePct = v
                    windowMaxPct = maxOf(windowMaxPct ?: v, v)
                }
                null
            }
            PID_ODO -> {
                lastOdoKm = v
                null
            }
            else -> null
        }
    }

    /**
     * Engine-off at the pump ends the session while the window is still open (auto-record stops
     * with the engine), so the rise is only visible at session end or in the next session. Flush
     * what the window already proves; the cross-session jump catches the rest.
     */
    fun onSessionEnd(tsMs: Long): Detected? =
        if (stationary) closeWindow(tsMs).also { stationary = false } else null

    private fun openWindow(tsMs: Long) {
        windowStartMs = tsMs
        windowEndMs = tsMs
        windowBasePct = lastLevelPct
        windowMaxPct = lastLevelPct
    }

    private fun closeWindow(tsMs: Long): Detected? {
        val start = windowStartMs
        val end = windowEndMs
        val base = windowBasePct
        val max = windowMaxPct
        windowStartMs = null
        windowEndMs = null
        windowBasePct = null
        windowMaxPct = null
        if (start == null || base == null || max == null) return null
        if (max - base < minRisePct) return null
        // end BEFORE the reset, or every event reports the closing sample's stamp instead of the
        // last level row that proved the rise - the test that caught this expected 120, got 500.
        return Detected(start, end ?: tsMs, base, max, lastOdoKm, false)
    }

    companion object {
        const val PID_SPEED = "010D"
        const val PID_LEVEL = "012F"
        const val PID_ODO = "01A6"
        const val PID_RPM = "010C"

        /** ~5 L in the Kylaq's 50 L tank; stops false events from stationary slosh/incline. */
        const val DEFAULT_MIN_RISE_PCT = 10.0
        const val STOP_KMH = 1.0
        /** RPM below this = engine off / cranking = stationary for refuel window (owner 2026-09-23 38.54L: gap 08:49-08:53 with RPM 0 and no 010D samples). */
        const val STOP_RPM = 500.0

        /**
         * Cross-session minimum rise percentage: 12.0% (~6 L in 50L tank).
         * Parking tilt, basement ramp slopes, cold-soak settling, and float sensor quantization
         * routinely cause +/-5-8% level variation between parking and starting (e.g. 47.8% -> 55.7%).
         * A genuine car refuel is >= 12% (~6 L minimum up to full tank 30-45 L fills).
         */
        const val DEFAULT_CROSS_SESSION_MIN_RISE_PCT = 12.0

        /**
         * The owner's 2026-09-17 refuel happened BETWEEN sessions: engine off at the pump ends
         * auto-recording, the fill raises the level, and the next session opens 93.7 % where the
         * last one left off at 37.6 %. The persisted stamp of the previous session's last level
         * row is the other half of this event.
         */
        fun crossSession(
            prevTsMs: Long,
            prevLevelPct: Double,
            prevOdoKm: Double?,
            firstTsMs: Long,
            firstLevelPct: Double,
            firstOdoKm: Double?,
            minRisePct: Double = DEFAULT_CROSS_SESSION_MIN_RISE_PCT
        ): Detected? {
            val rise = firstLevelPct - prevLevelPct
            if (rise < minRisePct) return null
            val startMs = minOf(prevTsMs, firstTsMs)
            val endMs = maxOf(prevTsMs, firstTsMs).let { if (it == startMs) it + 1 else it }
            return Detected(
                startMs, endMs, prevLevelPct, firstLevelPct,
                firstOdoKm ?: prevOdoKm, true
            )
        }
    }
}

/**
 * Consumption since a detected refuel event, from the app's own rows: distance from the odometer
 * (monotonic max - raw 01A6 frames regress on CAN/ELM transients, ledger 8.5, and an odometer
 * cannot unwind), fuel from the rate PID integrated over its own timeline, exactly as
 * [TripFuelSummary] does it so the two never disagree about a litre.
 */
/**
 * One session's rows through the detector, plus the stamps the cross-session jump needs from it
 * (first and last level row, first odometer). Shared by live finalize and by the one-time backfill
 * so both paths can never disagree about what a refuel looks like.
 */
object RefuelSessionScan {

    data class Result(
        val events: List<RefuelEventDetector.Detected>,
        val firstLevel: Pair<Long, Double>?,
        val lastLevel: Triple<Long, Double, Double?>?,
        val firstOdo: Double?
    )

    /** Engine off or no answer for longer than this may be a fuel stop: the level is compared across it. */
    private const val PART_GAP_MS = 60_000L

    /**
     * One trip can hold several fuel stops with the engine off. The gauge shows the new level only after
     * the restart, so the parts between the stops are compared like separate sessions.
     */
    fun scan(rows: List<SinceRefuelStats.Row>): Result {
        val sorted = rows.sortedBy { it.tsMs }
        val parts = mutableListOf<List<SinceRefuelStats.Row>>()
        var from = 0
        var running: Long? = null
        var answered: Long? = null
        for ((i, r) in sorted.withIndex()) {
            val v = r.value ?: continue
            val engineOn = TripFuelSummary.normalizePidKey(r.pid) == RefuelEventDetector.PID_RPM && v >= RefuelEventDetector.STOP_RPM
            val silent = answered?.let { r.tsMs - it > PART_GAP_MS } ?: false
            val restarted = engineOn && (running?.let { r.tsMs - it > PART_GAP_MS } ?: false)
            if (i > from && (silent || restarted)) { parts += sorted.subList(from, i); from = i }
            if (engineOn) running = r.tsMs
            answered = r.tsMs
        }
        parts += sorted.subList(from, sorted.size)

        val events = mutableListOf<RefuelEventDetector.Detected>()
        var firstLevel: Pair<Long, Double>? = null
        var lastLevel: Triple<Long, Double, Double?>? = null
        var firstOdo: Double? = null
        var lastOdo: Double? = null
        for (part in parts) {
            val p = scanPart(part)
            val before = lastLevel
            val now = p.firstLevel
            if (before != null && now != null) {
                // A rise that was already seen while standing is not counted a second time.
                val seen = events.lastOrNull()?.takeIf { it.windowEndMs >= before.first - PART_GAP_MS }?.levelAfterPct
                RefuelEventDetector.crossSession(
                    before.first, maxOf(before.second, seen ?: before.second), before.third ?: lastOdo, now.first, now.second, p.firstOdo
                )?.let { events += it }
            }
            events += p.events
            if (firstLevel == null) firstLevel = p.firstLevel
            p.lastLevel?.let { lastLevel = it }
            if (firstOdo == null) firstOdo = p.firstOdo
            p.lastLevel?.third?.let { lastOdo = it }
        }
        return Result(events, firstLevel, lastLevel, firstOdo)
    }

    private fun scanPart(rows: List<SinceRefuelStats.Row>): Result {
        val detector = RefuelEventDetector()
        val events = mutableListOf<RefuelEventDetector.Detected>()
        val levelRows = mutableListOf<Triple<Long, Double, Double?>>()
        var lastOdo: Double? = null
        var firstOdo: Double? = null
        var lastTs: Long? = null
        for (r in rows) {
            lastTs = r.tsMs
            val v = r.value
            val normPid = TripFuelSummary.normalizePidKey(r.pid)
            when (normPid) {
                RefuelEventDetector.PID_LEVEL -> if (v != null) {
                    levelRows.add(Triple(r.tsMs, v, lastOdo))
                }
                RefuelEventDetector.PID_ODO -> if (v != null) {
                    if (firstOdo == null) firstOdo = v
                    lastOdo = v
                }
            }
            detector.onSample(RefuelEventDetector.Sample(r.tsMs, normPid, v))?.let { events += it }
        }
        lastTs?.let { end -> detector.onSessionEnd(end)?.let { events += it } }

        fun windowMedian(list: List<Double>): Double {
            if (list.isEmpty()) return 0.0
            val sorted = list.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
        }

        val firstLevel = when {
            levelRows.isEmpty() -> null
            levelRows.size < 6 -> levelRows.first().first to levelRows.first().second
            else -> {
                val windowSize = (levelRows.size / 5).coerceIn(3, 10)
                val medianVal = windowMedian(levelRows.take(windowSize).map { it.second })
                levelRows.first().first to medianVal
            }
        }

        val lastLevel = when {
            levelRows.isEmpty() -> null
            levelRows.size < 6 -> Triple(levelRows.last().first, levelRows.last().second, levelRows.last().third)
            else -> {
                val windowSize = (levelRows.size / 5).coerceIn(3, 10)
                val medianVal = windowMedian(levelRows.takeLast(windowSize).map { it.second })
                Triple(levelRows.last().first, medianVal, levelRows.last().third)
            }
        }

        return Result(events, firstLevel, lastLevel, firstOdo)
    }
}

object SinceRefuelStats {

    data class Row(val tsMs: Long, val pid: String, val value: Double?)

    /**
     * Drivable-range ESTIMATE for the cluster's range readout: tank content from the level PID
     * and the (calibrated) capacity, at the selected tab's km/L. An estimate by construction -
     * level % is a sender curve, not a dipstick - so the UI labels it est everywhere.
     */
    fun rangeKm(levelPct: Double?, capacityL: Double, kmPerL: Double?): Double? {
        if (levelPct == null || kmPerL == null || kmPerL <= 0.0) return null
        return levelPct / 100.0 * capacityL * kmPerL
    }

    data class Stats(
        val distanceKm: Double,
        val fuelLiters: Double,
        val durationSec: Long,
        val avgSpeedKmh: Double?
    ) {
        val kmL: Double? get() = if (fuelLiters > 0.05 && distanceKm > 0.05) distanceKm / fuelLiters else null
    }

    private const val FUEL_DENSITY_KG_L = 0.745
    private const val MAX_GAP_MS = 15_000L

    fun summarize(rows: List<Row>): Stats {
        val sorted = rows.sortedBy { it.tsMs }
        if (sorted.isEmpty()) return Stats(0.0, 0.0, 0L, null)

        var firstOdo: Double? = null
        var maxOdo: Double? = null
        for (r in sorted) {
            val normPid = TripFuelSummary.normalizePidKey(r.pid)
            if (normPid != RefuelEventDetector.PID_ODO) continue
            val v = r.value ?: continue
            if (firstOdo == null) firstOdo = v
            maxOdo = maxOf(maxOdo ?: v, v)
        }
        val distanceKm = if (firstOdo != null && maxOdo != null) maxOf(0.0, maxOdo - firstOdo) else 0.0

        var fuelLiters = 0.0
        var prevRateTs: Long? = null
        var rateLh: Double? = null
        for (r in sorted) {
            val normPid = TripFuelSummary.normalizePidKey(r.pid)
            when (normPid) {
                "019D" -> {
                    val gps = r.value ?: continue
                    commitRate(prevRateTs, r.tsMs, rateLh)?.let { fuelLiters += it }
                    rateLh = gps * 3.6 / FUEL_DENSITY_KG_L
                    prevRateTs = r.tsMs
                }
                "015E" -> {
                    val lh = r.value ?: continue
                    commitRate(prevRateTs, r.tsMs, rateLh)?.let { fuelLiters += it }
                    rateLh = lh
                    prevRateTs = r.tsMs
                }
                else -> Unit
            }
        }

        val durationSec = if (sorted.size > 1) (sorted.last().tsMs - sorted.first().tsMs) / 1000L else 0L
        val avg = if (durationSec > 0) distanceKm / (durationSec / 3600.0) else null
        return Stats(distanceKm, fuelLiters, durationSec, avg)
    }

    private fun commitRate(prevTs: Long?, ts: Long, rate: Double?): Double? {
        if (prevTs == null || rate == null || ts <= prevTs) return null
        // Same limit as the trip total: a stop or a lost link inside a trip burns nothing.
        return rate * (ts - prevTs).coerceAtMost(MAX_GAP_MS) / 3_600_000.0
    }
}
