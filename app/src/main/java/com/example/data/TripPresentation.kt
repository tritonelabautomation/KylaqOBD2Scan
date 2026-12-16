package com.example.data

import com.example.data.db.entities.TripEntity
import java.util.Locale

/**
 * Pure presentation rules for the trip history.
 *
 * No Android types on purpose: these rules are the ones the unit tests exercise, and they
 * are deliberately honest about missing data. A trip that never captured a cluster odometer
 * reading must never be displayed as "0.0 km", because that silently invents distance.
 */
object TripPresentation {

    /**
     * A trip with `mergedIntoId` set is a retained leg of a consolidated parent. It stays in
     * the database (so no recording, telemetry sample or calculation is lost) but is not a
     * separate entry in the main trip history.
     */
    fun parentsOnly(trips: List<TripEntity>): List<TripEntity> =
        trips.filter { it.mergedIntoId.isNullOrBlank() }

    /** Retained legs of one consolidated parent, oldest first. */
    fun childrenOf(trips: List<TripEntity>, parentId: String): List<TripEntity> =
        trips.filter { it.mergedIntoId == parentId }.sortedBy { it.startTimestamp }

    /** `null`, negative or non-finite readings stay unknown ("--"). */
    fun formatOdometer(km: Double?): String {
        val value = km ?: return "--"
        if (!value.isFinite() || value < 0.0) return "--"
        return String.format(Locale.US, "%,.1f km", value)
    }

    /** A delta needs BOTH endpoints. One missing endpoint is not a zero-kilometre drive. */
    fun formatOdometerDelta(startKm: Double?, endKm: Double?): String {
        val start = startKm ?: return "--"
        val end = endKm ?: return "--"
        if (!start.isFinite() || !end.isFinite() || end < start) return "--"
        return String.format(Locale.US, "Δ +%,.1f km", end - start)
    }
}
