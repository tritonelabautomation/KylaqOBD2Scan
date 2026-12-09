package com.example.analysis

import com.example.data.FuelLogCodec
import com.example.data.RefuelBunkRecord
import com.example.data.db.entities.RefuelEventEntity
import com.example.engine.PowertrainModel
import java.util.Locale
import kotlin.math.abs

/**
 * Pure audit and calibration guard for distinguishing clean **Nozzle Auto-Cutoff** fills from
 * **Operator Overfills After Auto-Cutoff** (rounding up / brimming into the filler neck).
 *
 * Why this matters physically on the Škoda Kylaq:
 * - PID 012F measures a mechanical potentiometer float inside the main tank cavity that reaches its
 *   upper travel ceiling around nozzle auto-cutoff (~93.7%–99%).
 * - Fuel squeezed into the expansion headspace / filler neck *after* auto-cutoff increases pump
 *   litres while the float is saturated or barely moves.
 * - Treating an overfill as a linear auto-cutoff fill inflates `calibratedTankCapacityL` and skews
 *   per-station nozzle cutoff profiles.
 */
object AutoCutOverfillAuditor {

    /** Minimum extra litres above linear float expectation to flag a fill as > auto-cutoff. */
    const val EXCESS_OVER_FLOAT_THRESHOLD_L = 1.25

    /** Lower extra-litres threshold when PID 012F is pinned near 99–100% upper mechanical stop. */
    const val SATURATED_TOP_STOP_EXCESS_L = 0.75

    /** Minimum level-% overshoot above a known nozzle/vehicle auto-cut baseline to suspect top-off. */
    const val LEVEL_OVERSHOOT_PCT = 1.5

    /** On a 50 L tank without OBD level stamps, fills >= 91% of tank capacity (~45.5 L) merit confirmation. */
    const val NO_LEVEL_LARGE_FILL_FRACTION = 0.91

    enum class CutoffClassification {
        AUTO_CUTOFF,
        OVERFILLED_AFTER_AUTO_CUT,
        UNCONFIRMED;

        companion object {
            fun fromFlag(overfilledAfterAutoCut: Boolean?): CutoffClassification = when (overfilledAfterAutoCut) {
                false -> AUTO_CUTOFF
                true -> OVERFILLED_AFTER_AUTO_CUT
                null -> UNCONFIRMED
            }
        }
    }

    data class DraftAssessment(
        val isSuspectedOverfill: Boolean,
        val expectedAutoCutPct: Double?,
        val expectedAutoCutLitres: Double?,
        val excessLitres: Double?,
        val reason: String
    )

    data class FillAuditItem(
        val idMs: Long,
        val fuelEntryIdMs: Long?,
        val bunkRecordIdMs: Long?,
        val dateUtc: String,
        val stationName: String,
        val nozzleId: String?,
        val pumpLitres: Double,
        val startLevelPct: Double?,
        val postLevelPct: Double?,
        val odometerKm: Double?,
        val partial: Boolean,
        val overfilledAfterAutoCut: Boolean?,
        val expectedAutoCutPct: Double?,
        val expectedAutoCutLitres: Double?,
        val excessLitresOverAutoCut: Double?,
        val isSuspectedOverfill: Boolean,
        val reason: String
    ) {
        val classification: CutoffClassification
            get() = CutoffClassification.fromFlag(overfilledAfterAutoCut)

        /** True when this fill looks > auto-cutoff and the owner has not yet answered Yes or No. */
        val needsUserConfirmation: Boolean
            get() = !partial && overfilledAfterAutoCut == null && isSuspectedOverfill
    }

    /**
     * Pairs a [FuelLogCodec.FuelEntry] with its corresponding [RefuelBunkRecord], if one exists.
     */
    fun findMatchingBunkRecord(
        entry: FuelLogCodec.FuelEntry,
        bunkRecords: List<RefuelBunkRecord>,
        excludeIds: Set<Long> = emptySet()
    ): RefuelBunkRecord? {
        bunkRecords.firstOrNull { it.idMs == entry.idMs && it.idMs !in excludeIds }?.let { return it }
        return bunkRecords
            .filter { it.idMs !in excludeIds }
            .firstOrNull { rec ->
                val sameLitres = abs(rec.pumpLitres - entry.liters) <= 0.6
                val closeOdo = entry.odometerKm != null && rec.odometerKm != null &&
                    abs(rec.odometerKm - entry.odometerKm) <= 15.0
                val closeTime = abs(rec.idMs - entry.idMs) <= 24L * 3600L * 1000L
                sameLitres && (closeOdo || closeTime)
            }
    }

    private fun findMatchingRefuelEvent(
        idMs: Long,
        odometerKm: Double?,
        refuelEvents: List<RefuelEventEntity>,
        excludeIds: Set<Long>
    ): RefuelEventEntity? {
        return refuelEvents
            .filter { it.idMs !in excludeIds }
            .firstOrNull { ev ->
                val closeOdo = odometerKm != null && ev.odoKm != null && abs(ev.odoKm - odometerKm) <= 15.0
                val closeTime = abs(ev.tsEndMs - idMs) <= 48L * 3600L * 1000L
                closeOdo || closeTime
            }
    }

    private fun medianOrNull(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    /**
     * Evaluates a single candidate/draft fill (e.g. inside `RefuelLoggingDialog` before saving).
     */
    fun assessDraft(
        pumpLitres: Double,
        startLevelPct: Double?,
        postLevelPct: Double?,
        stationName: String = "",
        nozzleId: String? = null,
        partial: Boolean = false,
        bunkRecords: List<RefuelBunkRecord> = emptyList(),
        refuelEvents: List<RefuelEventEntity> = emptyList(),
        nominalTankL: Double = PowertrainModel.TANK_CAPACITY_L
    ): DraftAssessment {
        if (partial || pumpLitres <= 2.0) {
            return DraftAssessment(false, null, null, null, "")
        }
        val baselineTankL = deriveReferenceAutoCutTankL(emptyList(), bunkRecords, refuelEvents, nominalTankL)
        val expectedCutPct = deriveExpectedAutoCutPct(stationName, nozzleId, bunkRecords, refuelEvents, baselineTankL)
        return evaluateSignals(
            pumpLitres = pumpLitres,
            startLevelPct = startLevelPct,
            postLevelPct = postLevelPct,
            baselineTankL = baselineTankL,
            expectedAutoCutPct = expectedCutPct
        )
    }

    /**
     * Quick check used by [com.example.data.BunkNozzleStore] when auditing `RefuelBunkRecord` lists directly.
     */
    fun isRecordSuspectedOverfill(
        record: RefuelBunkRecord,
        allRecords: List<RefuelBunkRecord>,
        nominalTankL: Double = PowertrainModel.TANK_CAPACITY_L
    ): Boolean {
        if (record.overfilledAfterAutoCut == true) return true
        if (record.overfilledAfterAutoCut == false) return false
        val others = allRecords.filterNot { it.idMs == record.idMs }
        val hasSweep = record.hasMeasuredObdSweep
        return assessDraft(
            pumpLitres = record.pumpLitres,
            startLevelPct = if (hasSweep) record.startLevelPercent else null,
            postLevelPct = if (hasSweep) record.autoCutPercent else null,
            stationName = record.stationName,
            nozzleId = record.nozzleId,
            partial = false,
            bunkRecords = others,
            nominalTankL = nominalTankL
        ).isSuspectedOverfill
    }

    /**
     * Audits all past and recent fill-ups across [FuelLogCodec.FuelEntry], [RefuelBunkRecord], and
     * [RefuelEventEntity], returning newest-first [FillAuditItem] entries.
     */
    fun auditAll(
        fuelEntries: List<FuelLogCodec.FuelEntry>,
        bunkRecords: List<RefuelBunkRecord>,
        refuelEvents: List<RefuelEventEntity> = emptyList(),
        nominalTankL: Double = PowertrainModel.TANK_CAPACITY_L
    ): List<FillAuditItem> {
        val baselineTankL = deriveReferenceAutoCutTankL(fuelEntries, bunkRecords, refuelEvents, nominalTankL)

        data class RawRow(
            val idMs: Long,
            val fuelEntry: FuelLogCodec.FuelEntry?,
            val bunkRecord: RefuelBunkRecord?,
            val refuelEvent: RefuelEventEntity?
        )

        val usedBunkIds = mutableSetOf<Long>()
        val usedEventIds = mutableSetOf<Long>()
        val rows = mutableListOf<RawRow>()

        for (entry in fuelEntries.sortedByDescending { it.idMs }) {
            val bunk = findMatchingBunkRecord(entry, bunkRecords, usedBunkIds)?.also { usedBunkIds += it.idMs }
            val ev = findMatchingRefuelEvent(entry.idMs, entry.odometerKm, refuelEvents, usedEventIds)?.also { usedEventIds += it.idMs }
            rows += RawRow(entry.idMs, entry, bunk, ev)
        }

        for (bunk in bunkRecords.sortedByDescending { it.idMs }) {
            if (bunk.idMs in usedBunkIds) continue
            val ev = findMatchingRefuelEvent(bunk.idMs, bunk.odometerKm, refuelEvents, usedEventIds)?.also { usedEventIds += it.idMs }
            rows += RawRow(bunk.idMs, null, bunk, ev)
        }

        return rows.sortedByDescending { it.idMs }.map { row ->
            val e = row.fuelEntry
            val b = row.bunkRecord
            val ev = row.refuelEvent

            val pumpL = e?.liters ?: b?.pumpLitres ?: ev?.calibratedPumpL ?: 0.0
            val station = (e?.station?.takeIf { it.isNotBlank() } ?: b?.stationName ?: "Petrol Station")
            val nozzle = b?.nozzleId
            val odo = e?.odometerKm ?: b?.odometerKm ?: ev?.odoKm
            val partial = e?.partial ?: false
            val overfilled = e?.overfilledAfterAutoCut ?: b?.overfilledAfterAutoCut

            val rawStart = if (b != null && b.hasMeasuredObdSweep) b.startLevelPercent else ev?.levelBeforePct
            val rawPost = if (b != null && b.hasMeasuredObdSweep) b.autoCutPercent else ev?.levelAfterPct
            // Guard against placeholder default (start=0.0, post=100.0) when user left OBD fields blank on a manual receipt
            val hasValidLevels = rawStart != null && rawPost != null &&
                rawPost > rawStart &&
                !(rawStart <= 0.05 && rawPost >= 99.9)

            val startPct = if (hasValidLevels) rawStart else null
            val postPct = if (hasValidLevels) rawPost else null

            val otherBunks = bunkRecords.filterNot { it.idMs == b?.idMs }
            val otherEvents = refuelEvents.filterNot { it.idMs == ev?.idMs }
            val expectedCutPct = deriveExpectedAutoCutPct(station, nozzle, otherBunks, otherEvents, baselineTankL)

            val eval = if (partial || pumpL <= 2.0) {
                DraftAssessment(false, expectedCutPct, null, null, "")
            } else {
                evaluateSignals(
                    pumpLitres = pumpL,
                    startLevelPct = startPct,
                    postLevelPct = postPct,
                    baselineTankL = baselineTankL,
                    expectedAutoCutPct = expectedCutPct
                )
            }

            FillAuditItem(
                idMs = row.idMs,
                fuelEntryIdMs = e?.idMs,
                bunkRecordIdMs = b?.idMs,
                dateUtc = e?.dateUtc ?: b?.timestampUtc ?: "",
                stationName = station,
                nozzleId = nozzle,
                pumpLitres = pumpL,
                startLevelPct = startPct,
                postLevelPct = postPct,
                odometerKm = odo,
                partial = partial,
                overfilledAfterAutoCut = overfilled,
                expectedAutoCutPct = eval.expectedAutoCutPct,
                expectedAutoCutLitres = eval.expectedAutoCutLitres,
                excessLitresOverAutoCut = eval.excessLitres,
                isSuspectedOverfill = eval.isSuspectedOverfill,
                reason = eval.reason
            )
        }
    }

    /**
     * Re-derives the vehicle's clean auto-cutoff tank capacity from non-overfilled fills.
     *
     * - Confirmed `overfilledAfterAutoCut == true` fills are ALWAYS excluded.
     * - Unconfirmed fills (`null`) that trigger `isSuspectedOverfill` are ALSO excluded until the
     *   owner confirms whether the attendant stopped at auto-cutoff (`false`) or topped off (`true`).
     * - Confirmed `overfilledAfterAutoCut == false` fills are ALWAYS included (within physical `30..80 L`).
     */
    fun recomputeCleanTankCapacityL(
        fuelEntries: List<FuelLogCodec.FuelEntry>,
        bunkRecords: List<RefuelBunkRecord>,
        refuelEvents: List<RefuelEventEntity> = emptyList(),
        defaultCapacityL: Double = PowertrainModel.TANK_CAPACITY_L
    ): Double {
        val audited = auditAll(fuelEntries, bunkRecords, refuelEvents, defaultCapacityL)
        val cleanImplied = audited.mapNotNull { item ->
            if (item.partial || item.pumpLitres <= 2.0) return@mapNotNull null
            if (item.overfilledAfterAutoCut == true) return@mapNotNull null
            if (item.overfilledAfterAutoCut == null && item.isSuspectedOverfill) return@mapNotNull null
            val start = item.startLevelPct ?: return@mapNotNull null
            val post = item.postLevelPct ?: return@mapNotNull null
            if (start <= 0.05 && post >= 99.9) return@mapNotNull null
            val rise = post - start
            if (rise < 10.0) return@mapNotNull null
            val implied = item.pumpLitres / (rise / 100.0)
            val minAllowed = if (item.overfilledAfterAutoCut == false) 45.0 else 46.0
            val maxAllowed = if (item.overfilledAfterAutoCut == false) 58.0 else 54.5
            implied.takeIf { it in minAllowed..maxAllowed }
        }
        return medianOrNull(cleanImplied) ?: defaultCapacityL
    }

    private fun deriveReferenceAutoCutTankL(
        fuelEntries: List<FuelLogCodec.FuelEntry>,
        bunkRecords: List<RefuelBunkRecord>,
        refuelEvents: List<RefuelEventEntity>,
        nominalTankL: Double
    ): Double {
        val entryFlagById = fuelEntries.associate { it.idMs to it.overfilledAfterAutoCut }

        // 1. Highest priority: fills explicitly confirmed by the owner as Stopped at Auto-Cutoff (false).
        val confirmedCaps = bunkRecords.mapNotNull { rec ->
            val flag = entryFlagById[rec.idMs] ?: rec.overfilledAfterAutoCut
            val rise = rec.autoCutPercent - rec.startLevelPercent
            if (flag == false && rec.hasMeasuredObdSweep && rise >= 10.0 && rec.pumpLitres > 2.0) {
                (rec.pumpLitres / (rise / 100.0)).takeIf { it in 45.0..58.0 }
            } else null
        }
        medianOrNull(confirmedCaps)?.let { return it }

        // 2. Fallback: unconfirmed fills whose excess vs nominal tank is within normal auto-cut tolerance.
        val plausibleUnconfirmed = bunkRecords.mapNotNull { rec ->
            val flag = entryFlagById[rec.idMs] ?: rec.overfilledAfterAutoCut
            if (flag == true || !rec.hasMeasuredObdSweep) return@mapNotNull null
            val rise = rec.autoCutPercent - rec.startLevelPercent
            if (rise < 10.0 || rec.pumpLitres <= 2.0) return@mapNotNull null
            val expectedNominal = (rise / 100.0) * nominalTankL
            if (rec.pumpLitres - expectedNominal >= EXCESS_OVER_FLOAT_THRESHOLD_L) return@mapNotNull null
            (rec.pumpLitres / (rise / 100.0)).takeIf { it in 46.0..54.5 }
        }
        medianOrNull(plausibleUnconfirmed)?.let { return it }

        // 3. Calibrated Room refuel events within normal auto-cut tolerance.
        val eventCaps = refuelEvents.mapNotNull { ev ->
            val pump = ev.calibratedPumpL ?: return@mapNotNull null
            val rise = ev.levelAfterPct - ev.levelBeforePct
            if (rise < 10.0 || pump <= 2.0) return@mapNotNull null
            if (ev.levelBeforePct <= 0.05 && ev.levelAfterPct >= 99.9) return@mapNotNull null
            val expectedNominal = (rise / 100.0) * nominalTankL
            if (pump - expectedNominal >= EXCESS_OVER_FLOAT_THRESHOLD_L) return@mapNotNull null
            (pump / (rise / 100.0)).takeIf { it in 46.0..54.5 }
        }
        return medianOrNull(eventCaps) ?: nominalTankL
    }

    private fun deriveExpectedAutoCutPct(
        stationName: String,
        nozzleId: String?,
        bunkRecords: List<RefuelBunkRecord>,
        @Suppress("UNUSED_PARAMETER") refuelEvents: List<RefuelEventEntity>,
        baselineTankL: Double
    ): Double? {
        val normStation = stationName.trim().lowercase(Locale.US)
        if (normStation.isBlank() || normStation == "petrol station" || normStation == "petrol pump") {
            return null
        }
        val normNozzle = nozzleId?.trim()?.lowercase(Locale.US)

        // Different stations/nozzles legitimately have distinct backpressure cutoff thresholds
        // (e.g. 93.7% vs 98.5%), so expected auto-cutoff % is scoped to the SAME station + nozzle.
        val sameNozzleConfirmed = bunkRecords.filter { rec ->
            rec.overfilledAfterAutoCut == false &&
                rec.autoCutPercent >= 85.0 &&
                rec.stationName.trim().lowercase(Locale.US) == normStation &&
                (normNozzle == null || rec.nozzleId.trim().lowercase(Locale.US) == normNozzle)
        }.map { it.autoCutPercent }
        medianOrNull(sameNozzleConfirmed)?.let { return it }

        val sameNozzlePlausible = bunkRecords.filter { rec ->
            val rise = rec.autoCutPercent - rec.startLevelPercent
            val expectedL = (rise / 100.0) * baselineTankL
            rec.overfilledAfterAutoCut != true &&
                rec.autoCutPercent in 88.0..98.8 &&
                rise >= 10.0 &&
                (rec.pumpLitres - expectedL) < EXCESS_OVER_FLOAT_THRESHOLD_L &&
                rec.stationName.trim().lowercase(Locale.US) == normStation &&
                (normNozzle == null || rec.nozzleId.trim().lowercase(Locale.US) == normNozzle)
        }.map { it.autoCutPercent }
        return medianOrNull(sameNozzlePlausible)
    }

    private fun evaluateSignals(
        pumpLitres: Double,
        startLevelPct: Double?,
        postLevelPct: Double?,
        baselineTankL: Double,
        expectedAutoCutPct: Double?
    ): DraftAssessment {
        if (startLevelPct != null && postLevelPct != null && postLevelPct > startLevelPct) {
            val risePct = postLevelPct - startLevelPct
            if (risePct >= 8.0) {
                val floatExpectedL = (risePct / 100.0) * baselineTankL
                val excessOverFloatL = pumpLitres - floatExpectedL

                val baselineCutExpectedL = expectedAutoCutPct?.let { cutPct ->
                    if (cutPct > startLevelPct) ((cutPct - startLevelPct) / 100.0) * baselineTankL else null
                }
                val excessOverBaselineCutL = baselineCutExpectedL?.let { pumpLitres - it }

                // Signal 1: Pumped significantly more litres than the PID 012F % rise explains
                // (e.g. attendant kept filling into neck after float hit upper stop).
                if (excessOverFloatL >= EXCESS_OVER_FLOAT_THRESHOLD_L) {
                    return DraftAssessment(
                        isSuspectedOverfill = true,
                        expectedAutoCutPct = expectedAutoCutPct ?: postLevelPct,
                        expectedAutoCutLitres = floatExpectedL,
                        excessLitres = excessOverFloatL,
                        reason = String.format(
                            Locale.US,
                            "Pumped %.2f L vs ~%.2f L expected for %.1f%% → %.1f%% rise (+%.2f L past auto-cutoff).",
                            pumpLitres, floatExpectedL, startLevelPct, postLevelPct, excessOverFloatL
                        )
                    )
                }

                // Signal 2: Post-fill level % overshot learned nozzle/vehicle auto-cutoff AND litres exceed baseline cut.
                if (expectedAutoCutPct != null &&
                    baselineCutExpectedL != null &&
                    excessOverBaselineCutL != null &&
                    postLevelPct >= expectedAutoCutPct + LEVEL_OVERSHOOT_PCT &&
                    excessOverBaselineCutL >= 1.0
                ) {
                    return DraftAssessment(
                        isSuspectedOverfill = true,
                        expectedAutoCutPct = expectedAutoCutPct,
                        expectedAutoCutLitres = baselineCutExpectedL,
                        excessLitres = excessOverBaselineCutL,
                        reason = String.format(
                            Locale.US,
                            "Level reached %.1f%% vs typical %.1f%% auto-cutoff (~+%.2f L above auto-cut).",
                            postLevelPct, expectedAutoCutPct, excessOverBaselineCutL
                        )
                    )
                }

                // Signal 3: PID 012F pinned near 99–100% saturation stop with extra litres above sweep.
                if (postLevelPct >= 99.0 && excessOverFloatL >= SATURATED_TOP_STOP_EXCESS_L) {
                    return DraftAssessment(
                        isSuspectedOverfill = true,
                        expectedAutoCutPct = expectedAutoCutPct ?: 98.5,
                        expectedAutoCutLitres = floatExpectedL,
                        excessLitres = excessOverFloatL,
                        reason = String.format(
                            Locale.US,
                            "Tank float pinned at %.1f%% ceiling with +%.2f L above linear %.1f L tank sweep.",
                            postLevelPct, excessOverFloatL, baselineTankL
                        )
                    )
                }

                return DraftAssessment(
                    isSuspectedOverfill = false,
                    expectedAutoCutPct = expectedAutoCutPct ?: postLevelPct,
                    expectedAutoCutLitres = floatExpectedL,
                    excessLitres = excessOverFloatL,
                    reason = ""
                )
            }
        }

        // Signal 4: Past fill-up logged without OBD level stamps, but pumped volume exceeds ~91% of tank capacity.
        val largeFillThresholdL = baselineTankL * NO_LEVEL_LARGE_FILL_FRACTION
        if (pumpLitres >= largeFillThresholdL) {
            val estExcess = pumpLitres - largeFillThresholdL
            return DraftAssessment(
                isSuspectedOverfill = true,
                expectedAutoCutPct = expectedAutoCutPct,
                expectedAutoCutLitres = largeFillThresholdL,
                excessLitres = estExcess,
                reason = String.format(
                    Locale.US,
                    "Large %.2f L fill on a %.1f L tank (exceeds typical ~%.1f L auto-cutoff capacity).",
                    pumpLitres, baselineTankL, largeFillThresholdL
                )
            )
        }

        return DraftAssessment(false, expectedAutoCutPct, null, null, "")
    }
}
