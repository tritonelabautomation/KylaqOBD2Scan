package com.example.data

import com.example.data.db.entities.TripEntity

/**
 * Read-only roll-up of a consolidated parent plus its retained legs.
 *
 * The parent's own stored metrics (max RPM, top speed, coolant, voltage, health score) are
 * NEVER recomputed here: those come from the original recording and are still shown as-is in
 * the trip detail. This summary only adds the totals that a merged run spans, so existing
 * trip data and calculations are preserved.
 */
data class ConsolidatedTripSummary(
    val parentId: String,
    val legCount: Int,
    val totalDurationSeconds: Long,
    val totalSamples: Int,
    val totalRawFrames: Int,
    /** Null when no leg has a captured start reading. */
    val startOdometerKm: Double?,
    /** Null when no leg has a captured end reading. */
    val endOdometerKm: Double?
)

object TripConsolidation {
    fun summarize(parent: TripEntity, children: List<TripEntity>): ConsolidatedTripSummary {
        // Only legs actually linked to this parent count; unrelated trips must not leak in.
        val legs = (listOf(parent) + TripPresentation.childrenOf(children, parent.id))
            .distinctBy { it.id }
            .sortedBy { it.startTimestamp }
        return ConsolidatedTripSummary(
            parentId = parent.id,
            legCount = legs.size,
            totalDurationSeconds = legs.sumOf { it.durationSeconds.coerceAtLeast(0L) },
            totalSamples = legs.sumOf { it.sampleCount.coerceAtLeast(0) },
            totalRawFrames = legs.sumOf { it.rawLogCount.coerceAtLeast(0) },
            startOdometerKm = legs.firstOrNull()?.startOdometerKm,
            endOdometerKm = legs.lastOrNull()?.endOdometerKm
        )
    }
}
