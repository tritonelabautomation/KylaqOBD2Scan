package com.example.analysis

import com.example.engine.PowertrainModel
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Objective ECU Engine Refinement, Smoothness & Cabin NVH Analyzer + Driver Feel Correlator
 * for the 3-cylinder Škoda Kylaq 1.0 TSI (EA211) + AQ250 6AT.
 *
 * Why 3-cylinder refinement varies noticeably from trip to trip:
 * - **Low-RPM Lugging (1,000–1,460 RPM under load)**: A 3-cylinder fires 1.5 times per revolution
 *   (25–36 Hz at 1,000–1,460 RPM), exciting engine-mount and cabin boom modes when D-mode holds high gears.
 * - **Cylinder Combustion Pressure & Turbo Spool (PID 0162 / 010B)**: Light part-throttle torque
 *   and off-boost operation dramatically quieten firewall thrum and wastegate noise.
 * - **Warm Idle RPM Stability (PID 010C σ)**: Tighter idle RPM standard deviation reflects clean
 *   injector balance and low accessory-belt torsional load.
 * - **Thermal Friction Sweet Spot (88–107 °C Coolant, PID 0105)** & **Fuel Stoichiometry (PID 0107 LTFT)**.
 *
 * Pure Kotlin; uses ONLY real measured telemetry from current and historical trips (never fake baselines).
 */
object EngineRefinementAnalyzer {

    val POSITIVE_FEEL_TAGS = listOf(
        "Smooth Engine",
        "Less Cabin Sound",
        "Quiet Idle",
        "Crisp Throttle"
    )

    val NEGATIVE_FEEL_TAGS = listOf(
        "3-Cyl Drone",
        "Low-RPM Lugging",
        "Rough Vibration",
        "Loud Engine Sound"
    )

    val ALL_FEEL_TAGS = POSITIVE_FEEL_TAGS + NEGATIVE_FEEL_TAGS

    data class TripRefinementProfile(
        val tripId: String,
        val startTimestampMs: Long,
        val distanceKm: Double,
        /** % of moving time spent lugging in 1,000–1,460 RPM under load (>=45 Nm or MAP >=92 kPa). */
        val lowRpmLuggingPct: Double?,
        /** Warm stationary idle RPM standard deviation (lower = smoother 3-cyl idle). */
        val idleRpmJitter: Double?,
        /** Mean measured cylinder torque (PID 0162, Nm). */
        val meanTorqueNm: Double?,
        /** % of moving time in positive turbo boost (PID 010B > 105 kPa). */
        val boostActivePct: Double?,
        /** Peak engine RPM during trip. */
        val maxRpm: Double?,
        /** % of samples inside the 88–107 °C EA211 low-friction thermal window. */
        val warmSweetSpotPct: Double?,
        /** Mean Long-Term Fuel Trim (PID 0107, %). */
        val meanLtftPct: Double?,
        /** Short-Term Fuel Trim standard deviation (PID 0106, %). */
        val stftJitterPct: Double?,
        /** Objective 0..100 ECU refinement & cabin-calmness index. */
        val ecuRefinementScore: Int,
        /** Optional 1..5 ★ subjective rating logged by the driver. */
        val driverRating: Int? = null,
        val driverTags: List<String> = emptyList(),
        val driverNote: String? = null,
        val fuelBatchLabel: String? = null
    )

    data class ComparisonResult(
        val current: TripRefinementProfile,
        val peerCount: Int,
        val peerAvgScore: Double?,
        val deltaScore: Double?,
        val peerAvgLuggingPct: Double?,
        val deltaLuggingPct: Double?,
        val peerAvgIdleJitter: Double?,
        val deltaIdleJitter: Double?,
        val peerAvgMeanTorqueNm: Double?,
        val deltaMeanTorqueNm: Double?,
        val peerAvgBoostPct: Double?,
        val deltaBoostPct: Double?,
        val peerAvgLtftPct: Double?,
        val deltaAbsLtftPct: Double?,
        val priorRatedTripCount: Int,
        val priorAvgDriverRating: Double?,
        val headlineVerdict: String,
        val bulletInsights: List<String>,
        val driverCorrelationNote: String?
    )

    fun buildProfile(
        tripId: String,
        startTimestampMs: Long,
        samples: List<TripFuelSummary.SamplePoint>,
        fuelSummary: TripFuelSummary.Summary,
        passengerResult: PassengerLoadAnalyzer.Result? = null,
        driverRating: Int? = null,
        driverTags: List<String> = emptyList(),
        driverNote: String? = null,
        fuelBatchLabel: String? = null
    ): TripRefinementProfile {
        val byPid = samples.groupBy { TripFuelSummary.normalizePidKey(it.pid) }
        val speedSeries = (byPid["010D"] ?: emptyList())
            .mapNotNull { p -> p.value?.let { p.timestampMs to it } }
            .sortedBy { it.first }
        val rpmSeries = (byPid["010C"] ?: emptyList())
            .mapNotNull { p -> p.value?.let { p.timestampMs to it } }
            .sortedBy { it.first }
        val mapSeries = (byPid["010B"] ?: emptyList())
            .mapNotNull { p -> p.value?.let { p.timestampMs to it } }
            .sortedBy { it.first }
        val coolantSeries = (byPid["0105"] ?: emptyList())
            .mapNotNull { p -> p.value?.let { p.timestampMs to it } }
            .sortedBy { it.first }
        val ltftValues = (byPid["0107"] ?: emptyList()).mapNotNull { it.value }
        val stftValues = (byPid["0106"] ?: emptyList()).mapNotNull { it.value }

        val torqueRef = fuelSummary.torqueReferenceNm ?: PowertrainModel.PEAK_TORQUE_NM
        val torqueSeries = (byPid["0162"] ?: emptyList())
            .mapNotNull { p -> p.value?.let { p.timestampMs to PowertrainModel.torqueNmFromPercent(it, torqueRef) } }
            .sortedBy { it.first }

        // 1. Low-RPM lugging exposure while moving (>5 km/h)
        var movingSec = 0.0
        var luggingSec = 0.0
        for (i in 1 until rpmSeries.size) {
            val (t0, _) = rpmSeries[i - 1]
            val (t1, rpm) = rpmSeries[i]
            val dt = (t1 - t0) / 1000.0
            if (dt !in 0.05..10.0) continue
            val spd = valueAt(speedSeries, t1) ?: 0.0
            if (spd > 5.0 && rpm > 550.0) {
                movingSec += dt
                val tq = valueAt(torqueSeries, t1)
                val map = valueAt(mapSeries, t1)
                val underLoad = when {
                    tq != null -> tq >= 45.0
                    map != null -> map >= 92.0
                    else -> true
                }
                if (rpm in 1000.0..1460.0 && underLoad) {
                    luggingSec += dt
                }
            }
        }
        val luggingPct = if (movingSec >= 15.0) (luggingSec / movingSec) * 100.0 else null

        // 2. Stationary warm-idle RPM stability (std-dev across 620..1020 RPM when speed <= 1 km/h)
        val idleRpms = rpmSeries.mapNotNull { (ts, rpm) ->
            val spd = valueAt(speedSeries, ts) ?: 0.0
            val cool = valueAt(coolantSeries, ts)
            val isWarmOrUnknown = cool == null || cool >= 75.0
            if (spd <= 1.0 && rpm in 620.0..1020.0 && isWarmOrUnknown) rpm else null
        }
        val idleJitter = if (idleRpms.size >= 8) stdDev(idleRpms) else null

        // 3. Mean torque & boost active %
        val meanTorque = passengerResult?.meanTorqueNm
            ?: torqueSeries.takeIf { it.isNotEmpty() }?.map { it.second }?.average()
            ?: fuelSummary.meanTorqueNm

        val boostPct: Double? = passengerResult?.boostActivePct?.takeIf { mapSeries.size >= 4 }
            ?: run {
                var mSec = 0.0
                var bSec = 0.0
                for (i in 1 until mapSeries.size) {
                    val (t0, _) = mapSeries[i - 1]
                    val (t1, map) = mapSeries[i]
                    val dt = (t1 - t0) / 1000.0
                    if (dt in 0.05..10.0 && (valueAt(speedSeries, t1) ?: 0.0) > 3.0) {
                        mSec += dt
                        if (map > PassengerLoadAnalyzer.BOOST_THRESHOLD_KPA) bSec += dt
                    }
                }
                if (mSec >= 10.0) (bSec / mSec) * 100.0 else null
            }

        val maxRpm = rpmSeries.maxOfOrNull { it.second } ?: passengerResult?.maxRpm

        // 4. Thermal low-friction window (88..107 °C)
        val warmPct = if (coolantSeries.size >= 5) {
            (coolantSeries.count { it.second in 88.0..107.0 }.toDouble() / coolantSeries.size) * 100.0
        } else null

        // 5. Fuel trims
        val meanLtft = ltftValues.takeIf { it.isNotEmpty() }?.average()
        val stftJitter = if (stftValues.size >= 6) stdDev(stftValues) else null

        // Objective ECU Refinement Score (0..100): starts at 78 neutral baseline, adjusts by measured NVH levers
        var score = 78.0
        luggingPct?.let { pct ->
            // 0% lugging -> +8 pts; 25% lugging -> -12 pts
            score += (8.0 - pct * 0.8).coerceIn(-16.0, 8.0)
        }
        boostPct?.let { pct ->
            // <=5% boost -> +6 pts; 30% boost -> -8 pts
            score += (7.5 - pct * 0.5).coerceIn(-12.0, 6.5)
        }
        meanTorque?.let { tq ->
            // ~30 Nm featherlight -> +5 pts; 90 Nm heavy -> -7 pts
            score += ((55.0 - tq) * 0.20).coerceIn(-9.0, 5.5)
        }
        idleJitter?.let { jit ->
            // <=8 RPM std-dev -> +5 pts; >=28 RPM -> -9 pts
            score += ((14.0 - jit) * 0.65).coerceIn(-10.0, 5.5)
        }
        warmPct?.let { wp ->
            // >=80% warm low-friction -> +3.5 pts; cold short run -> -4 pts
            score += ((wp - 60.0) * 0.10).coerceIn(-5.0, 3.5)
        }
        meanLtft?.let { ltft ->
            val absTrim = abs(ltft)
            // <=5% -> +2 pts; >=12% -> -5 pts
            score += ((7.0 - absTrim) * 0.55).coerceIn(-6.0, 2.5)
        }
        maxRpm?.let { peak ->
            if (peak <= 2900.0) score += 2.5 else if (peak >= 4500.0) score -= 3.5
        }

        val finalScore = score.roundToInt().coerceIn(35, 99)

        return TripRefinementProfile(
            tripId = tripId,
            startTimestampMs = startTimestampMs,
            distanceKm = fuelSummary.distanceKm,
            lowRpmLuggingPct = luggingPct,
            idleRpmJitter = idleJitter,
            meanTorqueNm = meanTorque,
            boostActivePct = boostPct,
            maxRpm = maxRpm,
            warmSweetSpotPct = warmPct,
            meanLtftPct = meanLtft,
            stftJitterPct = stftJitter,
            ecuRefinementScore = finalScore,
            driverRating = driverRating,
            driverTags = driverTags,
            driverNote = driverNote,
            fuelBatchLabel = fuelBatchLabel
        )
    }

    fun compare(
        current: TripRefinementProfile,
        historicalPeers: List<TripRefinementProfile>
    ): ComparisonResult {
        val validPeers = historicalPeers.filter { it.tripId != current.tripId && it.distanceKm >= 1.5 }
        val peerCount = validPeers.size

        val peerAvgScore = validPeers.takeIf { it.isNotEmpty() }?.map { it.ecuRefinementScore.toDouble() }?.average()
        val deltaScore = peerAvgScore?.let { current.ecuRefinementScore - it }

        val peerLugging = validPeers.mapNotNull { it.lowRpmLuggingPct }.takeIf { it.isNotEmpty() }?.average()
        val deltaLugging = if (current.lowRpmLuggingPct != null && peerLugging != null) current.lowRpmLuggingPct - peerLugging else null

        val peerIdle = validPeers.mapNotNull { it.idleRpmJitter }.takeIf { it.isNotEmpty() }?.average()
        val deltaIdle = if (current.idleRpmJitter != null && peerIdle != null) current.idleRpmJitter - peerIdle else null

        val peerTorque = validPeers.mapNotNull { it.meanTorqueNm }.takeIf { it.isNotEmpty() }?.average()
        val deltaTorque = if (current.meanTorqueNm != null && peerTorque != null) current.meanTorqueNm - peerTorque else null

        val peerBoost = validPeers.mapNotNull { it.boostActivePct }.takeIf { it.isNotEmpty() }?.average()
        val deltaBoost = if (current.boostActivePct != null && peerBoost != null) current.boostActivePct - peerBoost else null

        val peerLtft = validPeers.mapNotNull { it.meanLtftPct }.takeIf { it.isNotEmpty() }?.average()
        val deltaAbsLtft = if (current.meanLtftPct != null && peerLtft != null) abs(current.meanLtftPct) - abs(peerLtft) else null

        val ratedPeers = validPeers.filter { it.driverRating != null }
        val priorRatedCount = ratedPeers.size
        val priorAvgRating = ratedPeers.takeIf { it.isNotEmpty() }?.mapNotNull { it.driverRating?.toDouble() }?.average()

        val bullets = mutableListOf<String>()
        current.lowRpmLuggingPct?.let { lug ->
            val cmp = deltaLugging?.let {
                String.format(Locale.US, " (%s%.1f%% vs prev %d-trip avg %.1f%%)", if (it > 0) "+" else "", it, peerCount, peerLugging ?: 0.0)
            } ?: ""
            if (lug <= 6.0) {
                bullets += String.format(Locale.US, "Minimal 3-cyl low-RPM lugging: %.1f%% of moving time in 1,000–1,460 RPM load band%s — avoids 30 Hz cabin boom.", lug, cmp)
            } else {
                bullets += String.format(Locale.US, "Low-RPM lugging exposure: %.1f%% of moving time in 1,000–1,460 RPM load band%s.", lug, cmp)
            }
        }
        if (current.meanTorqueNm != null || current.boostActivePct != null) {
            val tqPart = current.meanTorqueNm?.let {
                val d = deltaTorque?.let { dt -> String.format(Locale.US, " (%s%.0f Nm vs prev)", if (dt > 0) "+" else "", dt) } ?: ""
                String.format(Locale.US, "mean torque %.0f Nm%s", it, d)
            }
            val boostPart = current.boostActivePct?.let {
                val d = deltaBoost?.let { db -> String.format(Locale.US, " (%s%.1f%% vs prev)", if (db > 0) "+" else "", db) } ?: ""
                String.format(Locale.US, "turbo boost active %.1f%%%s", it, d)
            }
            val joined = listOfNotNull(tqPart, boostPart).joinToString(" · ")
            bullets += "Combustion & boost load: $joined — lighter cylinder pressure directly reduces 3-cylinder firewall thrum."
        }
        current.idleRpmJitter?.let { jit ->
            val cmp = deltaIdle?.let {
                String.format(Locale.US, " (%s%.1f RPM vs prev %.1f RPM)", if (it > 0) "+" else "", it, peerIdle ?: 0.0)
            } ?: ""
            bullets += String.format(Locale.US, "Warm idle stability: ±%.1f RPM jitter%s.", jit, cmp)
        }
        current.meanLtftPct?.let { ltft ->
            val cmp = deltaAbsLtft?.let {
                if (it < -0.4) String.format(Locale.US, " (%.1f%% closer to ideal stoichiometry vs prev)", abs(it))
                else if (it > 0.4) String.format(Locale.US, " (+%.1f%% more trim compensation vs prev)", it)
                else ""
            } ?: ""
            bullets += String.format(Locale.US, "Fuel stoichiometry (LTFT 0107): %s%.1f%%%s.", if (ltft >= 0) "+" else "", ltft, cmp)
        }
        current.warmSweetSpotPct?.let { wp ->
            if (wp >= 75.0) {
                bullets += String.format(Locale.US, "Thermal friction sweet spot: %.0f%% of drive in 88–107 °C low-viscosity split-cooling window.", wp)
            }
        }

        val headline = when {
            peerCount == 0 ->
                String.format(Locale.US, "ECU Refinement %d/100 — Baseline Recorded (future drives compare here)", current.ecuRefinementScore)
            deltaScore != null && deltaScore >= 3.0 ->
                String.format(Locale.US, "More Refined & Quieter (+%.0f pts vs last %d trips · %d/100)", deltaScore, peerCount, current.ecuRefinementScore)
            deltaScore != null && deltaScore <= -3.0 ->
                String.format(Locale.US, "Higher Mechanical/Acoustic Load (%.0f pts vs last %d trips · %d/100)", deltaScore, peerCount, current.ecuRefinementScore)
            else ->
                String.format(Locale.US, "Consistent Engine Refinement (%d/100 vs %.0f avg across %d trips)", current.ecuRefinementScore, peerAvgScore ?: current.ecuRefinementScore.toDouble(), peerCount)
        }

        val driverCorrelation = current.driverRating?.let { rating ->
            val prevStr = priorAvgRating?.let {
                String.format(Locale.US, " (vs your %.1f★ avg across %d prior rated trip%s)", it, priorRatedCount, if (priorRatedCount == 1) "" else "s")
            } ?: ""
            when {
                rating >= 4 && current.ecuRefinementScore >= 80 ->
                    "Your ${rating}★ smooth/quiet rating$prevStr aligns with ECU telemetry: low 3-cylinder lugging, calm cylinder torque, and steady thermal/fuel-trim operation."
                rating >= 4 ->
                    "You rated this drive ${rating}★ smooth/quiet$prevStr. Even where OBD load was moderate, cabin acoustics & mount damping felt refined — saved as ground-truth feel for ${current.fuelBatchLabel ?: "this fuel batch"}."
                rating <= 2 && current.ecuRefinementScore < 76 ->
                    "Your ${rating}★ rough/noisy rating$prevStr is backed by OBD telemetry showing elevated low-RPM load, torque demand, or trim swing."
                else ->
                    "Recorded your ${rating}★ engine feel rating$prevStr for ${current.fuelBatchLabel ?: "this trip"} to track refinement across fuel bunks and mileage."
            }
        }

        return ComparisonResult(
            current = current,
            peerCount = peerCount,
            peerAvgScore = peerAvgScore,
            deltaScore = deltaScore,
            peerAvgLuggingPct = peerLugging,
            deltaLuggingPct = deltaLugging,
            peerAvgIdleJitter = peerIdle,
            deltaIdleJitter = deltaIdle,
            peerAvgMeanTorqueNm = peerTorque,
            deltaMeanTorqueNm = deltaTorque,
            peerAvgBoostPct = peerBoost,
            deltaBoostPct = deltaBoost,
            peerAvgLtftPct = peerLtft,
            deltaAbsLtftPct = deltaAbsLtft,
            priorRatedTripCount = priorRatedCount,
            priorAvgDriverRating = priorAvgRating,
            headlineVerdict = headline,
            bulletInsights = bullets,
            driverCorrelationNote = driverCorrelation
        )
    }

    private fun valueAt(series: List<Pair<Long, Double>>, ts: Long): Double? {
        if (series.isEmpty()) return null
        var lo = 0
        var hi = series.lastIndex
        var ans: Double? = null
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (series[mid].first <= ts) {
                ans = series[mid].second
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    private fun stdDev(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val mean = values.average()
        val variance = values.sumOf { (it - mean) * (it - mean) } / values.size
        return sqrt(variance)
    }
}
