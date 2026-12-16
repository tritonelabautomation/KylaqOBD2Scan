package com.example.data

import com.example.data.db.entities.TripEntity

/**
 * One row of the trip history. The Room trip is authoritative for consolidation state and
 * odometer readings; the [SavedRecording] supplies the per-session files used by the export,
 * rename and delete actions. A consolidated parent may exist in Room without a matching
 * session directory, and a legacy imported ZIP may have files but no Room row - both stay
 * visible rather than disappearing from the owner's history.
 */
data class TripListItem(
    val id: String,
    val title: String,
    val vehicle: String,
    val startTimeUtc: String,
    val startOdometerKm: Double?,
    val endOdometerKm: Double?,
    val legCount: Int,
    val recording: SavedRecording?
)

object TripListItems {
    fun build(trips: List<TripEntity>, recordings: List<SavedRecording>): List<TripListItem> {
        val byId = recordings.associateBy { it.metadata.sessionId }
        val parents = TripPresentation.parentsOnly(trips)
        val items = parents.map { trip ->
            val summary = TripConsolidation.summarize(trip, trips)
            TripListItem(
                id = trip.id,
                title = byId[trip.id]?.metadata?.sessionName ?: trip.title,
                vehicle = byId[trip.id]?.metadata?.vehicle ?: trip.vehicleName,
                startTimeUtc = byId[trip.id]?.metadata?.startTimeUtc ?: trip.startTimeUtc,
                startOdometerKm = summary.startOdometerKm,
                endOdometerKm = summary.endOdometerKm,
                legCount = summary.legCount,
                recording = byId[trip.id]
            )
        }.toMutableList()

        // File-only sessions that never made it into Room are still the owner's data.
        val roomIds = trips.map { it.id }.toHashSet()
        byId.values.filterNot { it.metadata.sessionId in roomIds }.forEach { rec ->
            items += TripListItem(
                id = rec.metadata.sessionId,
                title = rec.metadata.sessionName,
                vehicle = rec.metadata.vehicle,
                startTimeUtc = rec.metadata.startTimeUtc,
                startOdometerKm = null,
                endOdometerKm = null,
                legCount = 1,
                recording = rec
            )
        }
        return items.sortedByDescending { it.startTimeUtc }
    }
}
