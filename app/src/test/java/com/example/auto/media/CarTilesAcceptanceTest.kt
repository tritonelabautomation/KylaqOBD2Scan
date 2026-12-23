package com.example.auto.media

import com.example.analysis.AlertRules
import com.example.auto.media.CarTiles.Level
import com.example.model.RealtimeEconomySnapshot
import com.example.model.TripEconomyStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Supervisor acceptance test for the car tiles. Must pass unchanged. */
class CarTilesAcceptanceTest {
    private val live = mapOf("010D" to 50.0, "010C" to 2500.0, "0105" to 90.0, "0142" to 13.8, "012F" to 45.0)
    private val driving = RealtimeEconomySnapshot(
        instantKmL = 15.5, instantKmLDisplay = "15.5 km/L", smoothedKmL = 14.2, smoothedKmLDisplay = "14.2 km/L"
    )
    private val stats = TripEconomyStats(
        tripDurationSec = 1500, movingDurationSec = 1200, idleDurationSec = 300, distanceKm = 12.3,
        averageKmL = 16.7, isFuelIntegrated = true
    )

    private fun tile(
        id: String, numeric: Map<String, Double> = live, connected: Boolean = true,
        economy: RealtimeEconomySnapshot = driving, trip: TripEconomyStats = stats, recording: Boolean = true,
        limits: AlertRules.Thresholds = AlertRules.Thresholds()
    ) = CarTiles.build(CarTiles.Input(connected, numeric, economy, trip, recording), limits).single { it.id == id }

    private fun row(t: CarTiles.Tile, name: String) = t.details.single { it.first == name }.second

    @Test fun mileageIsNotShownAsLiveAfterDisconnect() {
        val t = tile("mileage", connected = false)
        assertEquals("--", t.value)
        assertEquals(Level.UNKNOWN, t.level)
        assertFalse("old mileage still in details: ${t.details}", t.details.any { "15.5" in it.second || "14.2" in it.second })
    }

    @Test fun mileageUsesTheRealDisplayFormat() {
        assertEquals("15.5", tile("mileage").value)
        assertEquals("km/L", tile("mileage").unit)
        val cut = tile("mileage", economy = driving.copy(instantKmL = 99.9, instantKmLDisplay = "99.9+ km/L"))
        assertEquals("99.9+", cut.value)
    }

    @Test fun mileageAtIdle() {
        val idle = RealtimeEconomySnapshot(isIdle = true, idleConsumptionLh = 0.9)
        assertEquals("0.9", tile("mileage", economy = idle).value)
        assertEquals("L/h", tile("mileage", economy = idle).unit)
        assertEquals("--", tile("mileage", economy = idle.copy(idleConsumptionLh = null)).value)
        assertEquals("--", tile("mileage", economy = driving.copy(isIdle = true, idleConsumptionLh = null)).value)
    }

    @Test fun tripAverageComesFromTheTripAndSmoothedIsNamedSmoothed() {
        assertTrue("16.7" in row(tile("mileage"), "Trip average"))
        assertTrue("14.2" in row(tile("mileage"), "Smoothed"))
        assertTrue(row(tile("mileage", recording = false), "Trip average").startsWith("--"))
        assertTrue(row(tile("mileage", trip = stats.copy(isFuelIntegrated = false)), "Trip average").startsWith("--"))
        assertTrue(row(tile("mileage", trip = stats.copy(averageKmL = 0.0)), "Trip average").startsWith("--"))
    }

    @Test fun onlyTheAppsOwnLimitsAreUsed() {
        fun lvl(id: String, pid: String, v: Double, t: AlertRules.Thresholds = AlertRules.Thresholds()) =
            tile(id, live + (pid to v), limits = t).level
        assertEquals(Level.NORMAL, lvl("coolant", "0105", 40.0))
        assertEquals(Level.NORMAL, lvl("coolant", "0105", 104.9))
        assertEquals(Level.BAD, lvl("coolant", "0105", 105.0))
        assertEquals(Level.WARN, lvl("fuel", "012F", 12.0))
        assertEquals(Level.NORMAL, lvl("fuel", "012F", 12.1))
        assertEquals(Level.NORMAL, lvl("rpm", "010C", 5499.0))
        assertEquals(Level.WARN, lvl("rpm", "010C", 5500.0))
        val own = AlertRules.Thresholds(coolantC = 95.0, fuelPct = 30.0, rpm = 3000.0)
        assertEquals(Level.BAD, lvl("coolant", "0105", 95.0, own))
        assertEquals(Level.WARN, lvl("fuel", "012F", 30.0, own))
        assertEquals(Level.WARN, lvl("rpm", "010C", 3000.0, own))
    }

    @Test fun batteryLimitsCountOnlyWhileTheEngineRuns() {
        fun lvl(v: Double, rpm: Double?) =
            tile("battery", if (rpm == null) mapOf("0142" to v) else mapOf("0142" to v, "010C" to rpm)).level
        assertEquals(Level.BAD, lvl(12.5, 800.0))
        assertEquals(Level.NORMAL, lvl(12.6, 800.0))
        assertEquals(Level.NORMAL, lvl(15.4, 800.0))
        assertEquals(Level.BAD, lvl(15.5, 800.0))
        assertEquals(Level.NORMAL, lvl(12.2, 0.0))
        assertEquals(Level.NORMAL, lvl(12.2, null))
        assertFalse("good" in tile("battery", live + ("0142" to 12.5)).caption.lowercase())
    }

    @Test fun valuesAreRounded() {
        assertEquals("105", tile("coolant", live + ("0105" to 104.9)).value)
        assertEquals("60", tile("speed", live + ("010D" to 59.6)).value)
        assertEquals("46", tile("fuel", live + ("012F" to 45.5)).value)
        assertEquals("2500", tile("rpm", live + ("010C" to 2499.7)).value)
    }

    @Test fun noRowsWithoutDataAndHonestNames() {
        val names = CarTiles.build(CarTiles.Input(true, live, driving, stats, true)).flatMap { t -> t.details.map { it.first } }
        for (n in listOf("Highest this trip", "Full", "Engine running", "Burning")) assertFalse(n, n in names)
        assertEquals("25 min", row(tile("trip_time"), "Trip duration"))
    }

    @Test fun tripTilesStayDuringAShortDisconnectWhileRecording() {
        assertEquals("12.3", tile("distance", connected = false).value)
        assertEquals("--", tile("distance", recording = false).value)
        assertEquals("--", tile("trip_time", recording = false).value)
    }
}
