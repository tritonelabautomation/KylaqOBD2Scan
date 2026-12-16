package com.example

import com.example.data.db.childLegCount
import com.example.data.db.entities.TripEntity
import com.example.data.db.formatOdoLine
import com.example.data.db.integrateDistanceKm
import com.example.data.db.visibleTrips
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure-JVM tests for merged-run visibility, ODO line formatting, and
 * speed-integration distance. No Android/Robolectric dependencies.
 */
class TripOdoMergeTest {

    private fun trip(
        id: String,
        mergedIntoId: String? = null,
        startOdometerKm: Double? = null,
        endOdometerKm: Double? = null,
        distanceKm: Double = 0.0
    ) = TripEntity(
        id = id,
        title = "Trip $id",
        startTimeUtc = "2026-09-01T05:00:00Z",
        mergedIntoId = mergedIntoId,
        startOdometerKm = startOdometerKm,
        endOdometerKm = endOdometerKm,
        distanceKm = distanceKm
    )

    @Test
    fun formatOdoLine_withOdometer_matchesSpec() {
        assertEquals(
            "ODO: Start 12,345.6 km → End 12,367.8 km (Δ +22.2 km)",
            formatOdoLine(12345.6, 12367.8, 22.2)
        )
    }

    @Test
    fun formatOdoLine_withTripEntity_matchesSpec() {
        assertEquals(
            "ODO: Start 12,345.6 km → End 12,367.8 km (Δ +22.2 km)",
            formatOdoLine(trip("t1", startOdometerKm = 12345.6, endOdometerKm = 12367.8, distanceKm = 22.2))
        )
    }

    @Test
    fun formatOdoLine_withoutOdometer_showsDistanceDelta() {
        assertEquals(
            "ODO: Start — → End — (Δ +22.2 km)",
            formatOdoLine(null, null, 22.2)
        )
    }

    @Test
    fun formatOdoLine_withoutData_showsNotRecorded() {
        assertEquals("ODO: not recorded", formatOdoLine(null, null, 0.0))
        assertEquals("ODO: not recorded", formatOdoLine(trip("t1")))
    }

    @Test
    fun integrateDistanceKm_constantSpeed_oneHour() {
        // 60 km/h for 1 hour = 60 km (trapezoidal over 3 samples).
        val samples = listOf(0L to 60.0, 1_800_000L to 60.0, 3_600_000L to 60.0)
        assertEquals(60.0, integrateDistanceKm(samples), 0.001)
    }

    @Test
    fun integrateDistanceKm_emptyAndSingle_returnsZero() {
        assertEquals(0.0, integrateDistanceKm(emptyList()), 0.001)
        assertEquals(0.0, integrateDistanceKm(listOf(0L to 60.0)), 0.001)
    }

    @Test
    fun integrateDistanceKm_unsortedInput_sortedInternally() {
        val samples = listOf(3_600_000L to 60.0, 0L to 60.0, 1_800_000L to 60.0)
        assertEquals(60.0, integrateDistanceKm(samples), 0.001)
    }

    @Test
    fun integrateDistanceKm_accelerating_trapezoidal() {
        // 0 -> 60 km/h over 1 hour: avg 30 km/h * 1 h = 30 km.
        val samples = listOf(0L to 0.0, 3_600_000L to 60.0)
        assertEquals(30.0, integrateDistanceKm(samples), 0.001)
    }

    @Test
    fun visibleTrips_hidesChildLegs() {
        val trips = listOf(
            trip("parent"),
            trip("leg1", mergedIntoId = "parent"),
            trip("leg2", mergedIntoId = "parent"),
            trip("solo")
        )
        assertEquals(listOf("parent", "solo"), visibleTrips(trips).map { it.id })
    }

    @Test
    fun childLegCount_countsLegs() {
        val trips = listOf(
            trip("parent"),
            trip("leg1", mergedIntoId = "parent"),
            trip("leg2", mergedIntoId = "parent"),
            trip("solo")
        )
        assertEquals(2, childLegCount(trips, "parent"))
        assertEquals(0, childLegCount(trips, "solo"))
    }
}
