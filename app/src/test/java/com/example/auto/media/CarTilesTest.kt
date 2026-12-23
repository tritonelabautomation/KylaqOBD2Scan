package com.example.auto.media

import com.example.model.RealtimeEconomySnapshot
import com.example.model.TripEconomyStats
import com.example.model.ValueSource
import org.junit.Assert.*
import org.junit.Test

/**
 * Unit tests for CarTiles.
 * Pure JVM tests - no Android dependencies.
 */
class CarTilesTest {

    private val connectedInput = CarTiles.Input(
        connected = true,
        numeric = mapOf(
            "010D" to 50.0,   // speed
            "010C" to 2500.0, // rpm
            "0105" to 90.0,   // coolant
            "0142" to 13.8,   // battery
            "012F" to 45.0    // fuel %
        ),
        economy = RealtimeEconomySnapshot(
            instantKmL = 15.5,
            instantKmLDisplay = "15.5 km/L",
            instantL100km = 6.45,
            instantL100kmDisplay = "6.5 L/100km",
            smoothedKmL = 14.2,
            smoothedKmLDisplay = "14.2 km/L",
            smoothedL100km = 7.04,
            smoothedL100kmDisplay = "7.0 L/100km",
            idleConsumptionLh = 0.8,
            isIdle = false,
            source = ValueSource.CALCULATED
        ),
        trip = TripEconomyStats(
            tripDurationSec = 3600,       // 1 hour
            movingDurationSec = 3000,
            idleDurationSec = 600,
            distanceKm = 50.0,
            averageSpeedKmh = 50.0,
            averageMovingSpeedKmh = 60.0,
            totalFuelLiters = 3.5,
            averageKmL = 14.3,
            averageL100km = 7.0,
            idleFuelLiters = 0.1,
            coastingFuelLiters = 0.2,
            fuelCutDurationSec = 30,
            sampleCount = 100,
            isFuelIntegrated = true
        ),
        recording = true
    )

    @Test
    fun `normal driving values - all tiles present with correct data`() {
        val tiles = CarTiles.build(connectedInput)

        assertEquals(8, tiles.size)

        // Verify order: speed, mileage, distance, rpm, coolant, battery, fuel, trip_time
        assertEquals("speed", tiles[0].id)
        assertEquals("mileage", tiles[1].id)
        assertEquals("distance", tiles[2].id)
        assertEquals("rpm", tiles[3].id)
        assertEquals("coolant", tiles[4].id)
        assertEquals("battery", tiles[5].id)
        assertEquals("fuel", tiles[6].id)
        assertEquals("trip_time", tiles[7].id)

        // Speed: 50 km/h
        assertEquals("50", tiles[0].value)
        assertEquals("km/h", tiles[0].unit)
        assertEquals(CarTiles.Level.NORMAL, tiles[0].level)

        // Mileage: 15.5 km/L
        assertEquals("15.5", tiles[1].value)
        assertEquals("km/L", tiles[1].unit)
        assertEquals(CarTiles.Level.NORMAL, tiles[1].level)

        // Distance: 50.0 km
        assertEquals("50.0", tiles[2].value)
        assertEquals("km", tiles[2].unit)
        assertEquals(CarTiles.Level.NORMAL, tiles[2].level)

        // RPM: 2500
        assertEquals("2500", tiles[3].value)
        assertEquals("rpm", tiles[3].unit)
        assertEquals(CarTiles.Level.NORMAL, tiles[3].level)

        // Coolant: 90°C
        assertEquals("90", tiles[4].value)
        assertEquals("°C", tiles[4].unit)
        assertEquals(CarTiles.Level.NORMAL, tiles[4].level)

        // Battery: 13.8V (charging)
        assertEquals("13.8", tiles[5].value)
        assertEquals("V", tiles[5].unit)
        assertEquals(CarTiles.Level.NORMAL, tiles[5].level)

        // Fuel: 45%
        assertEquals("45", tiles[6].value)
        assertEquals("%", tiles[6].unit)
        assertEquals(CarTiles.Level.NORMAL, tiles[6].level)

        // Trip time: 1 hour = 60 min -> "1:00 h : min"
        assertEquals("1:00", tiles[7].value)
        assertEquals("h : min", tiles[7].unit)
        assertEquals(CarTiles.Level.NORMAL, tiles[7].level)
    }

    @Test
    fun `each PID missing - shows UNKNOWN with --`() {
        // Missing speed
        val missingSpeed = connectedInput.copy(numeric = connectedInput.numeric - "010D")
        val tiles = CarTiles.build(missingSpeed)
        assertEquals("--", tiles[0].value)
        assertEquals(CarTiles.Level.UNKNOWN, tiles[0].level)
        assertEquals("Not available", tiles[0].caption)

        // Missing RPM
        val missingRpm = connectedInput.copy(numeric = connectedInput.numeric - "010C")
        val tiles2 = CarTiles.build(missingRpm)
        assertEquals("--", tiles2[3].value)
        assertEquals(CarTiles.Level.UNKNOWN, tiles2[3].level)

        // Missing coolant
        val missingCoolant = connectedInput.copy(numeric = connectedInput.numeric - "0105")
        val tiles3 = CarTiles.build(missingCoolant)
        assertEquals("--", tiles3[4].value)
        assertEquals(CarTiles.Level.UNKNOWN, tiles3[4].level)

        // Missing battery
        val missingBattery = connectedInput.copy(numeric = connectedInput.numeric - "0142")
        val tiles4 = CarTiles.build(missingBattery)
        assertEquals("--", tiles4[5].value)
        assertEquals(CarTiles.Level.UNKNOWN, tiles4[5].level)

        // Missing fuel
        val missingFuel = connectedInput.copy(numeric = connectedInput.numeric - "012F")
        val tiles5 = CarTiles.build(missingFuel)
        assertEquals("--", tiles5[6].value)
        assertEquals(CarTiles.Level.UNKNOWN, tiles5[6].level)
    }

    @Test
    fun `disconnected with old numbers in map - shows UNKNOWN not stale values`() {
        // Even though numeric map has values, connected=false means all PIDs show UNKNOWN
        val disconnected = connectedInput.copy(connected = false)
        val tiles = CarTiles.build(disconnected)

        assertEquals("--", tiles[0].value) // speed
        assertEquals(CarTiles.Level.UNKNOWN, tiles[0].level)
        assertEquals("--", tiles[3].value) // rpm
        assertEquals(CarTiles.Level.UNKNOWN, tiles[3].level)
        assertEquals("--", tiles[4].value) // coolant
        assertEquals(CarTiles.Level.UNKNOWN, tiles[4].level)
        assertEquals("--", tiles[5].value) // battery
        assertEquals(CarTiles.Level.UNKNOWN, tiles[5].level)
        assertEquals("--", tiles[6].value) // fuel
        assertEquals(CarTiles.Level.UNKNOWN, tiles[6].level)

        // Mileage shows -- for disconnected
        assertEquals("--", tiles[1].value)
        // Distance/trip_time depend on recording, not connected
        assertEquals("50.0", tiles[2].value)
        assertEquals("1:00", tiles[7].value)
    }

    @Test
    fun `not recording - distance and trip_time show No trip running`() {
        val notRecording = connectedInput.copy(recording = false)
        val tiles = CarTiles.build(notRecording)

        // Distance
        assertEquals("--", tiles[2].value)
        assertEquals("No trip running", tiles[2].caption)
        assertEquals(CarTiles.Level.UNKNOWN, tiles[2].level)
        assertEquals("--", tiles[2].details[0].second)

        // Trip time
        assertEquals("--", tiles[7].value)
        assertEquals("No trip running", tiles[7].caption)
        assertEquals(CarTiles.Level.UNKNOWN, tiles[7].level)
        assertEquals("--", tiles[7].details[0].second)
        assertEquals("--", tiles[7].details[1].second)
        assertEquals("--", tiles[7].details[2].second)
    }

    @Test
    fun `idle - mileage shows L h only if idleConsumptionLh not null`() {
        // Idle with idleConsumptionLh present
        val idleWithLh = connectedInput.copy(
            economy = connectedInput.economy.copy(isIdle = true, idleConsumptionLh = 0.9)
        )
        val tiles = CarTiles.build(idleWithLh)
        assertEquals("0.9", tiles[1].value)
        assertEquals("L/h", tiles[1].unit)
        assertEquals("0.9 L/h (idle)", tiles[1].caption)

        // Idle WITHOUT idleConsumptionLh - should show -- (not 0)
        val idleWithoutLh = connectedInput.copy(
            economy = connectedInput.economy.copy(isIdle = true, idleConsumptionLh = null)
        )
        val tiles2 = CarTiles.build(idleWithoutLh)
        assertEquals("--", tiles2[1].value)
        assertEquals(CarTiles.Level.UNKNOWN, tiles2[1].level)
    }

    @Test
    fun `key() stable for equal data and changed for new data`() {
        val tiles1 = CarTiles.build(connectedInput)
        val tiles2 = CarTiles.build(connectedInput)

        // Same input -> same keys
        for (i in 0 until tiles1.size) {
            assertEquals("Tile $i key should be stable", tiles1[i].key(), tiles2[i].key())
        }

        // Different speed -> speed tile key changes
        val differentSpeed = connectedInput.copy(numeric = connectedInput.numeric + ("010D" to 60.0))
        val tiles3 = CarTiles.build(differentSpeed)
        assertNotEquals("Speed tile key should change", tiles1[0].key(), tiles3[0].key())
        // But other tiles unchanged
        assertEquals("Mileage tile key should be stable", tiles1[1].key(), tiles3[1].key())
        assertEquals("Distance tile key should be stable", tiles1[2].key(), tiles3[2].key())

        // Different RPM -> rpm tile key changes
        val differentRpm = connectedInput.copy(numeric = connectedInput.numeric + ("010C" to 3000.0))
        val tiles4 = CarTiles.build(differentRpm)
        assertNotEquals("RPM tile key should change", tiles1[3].key(), tiles4[3].key())

        // Different coolant -> coolant tile key changes
        val differentCoolant = connectedInput.copy(numeric = connectedInput.numeric + ("0105" to 95.0))
        val tiles5 = CarTiles.build(differentCoolant)
        assertNotEquals("Coolant tile key should change", tiles1[4].key(), tiles5[4].key())

        // Different battery -> battery tile key changes
        val differentBattery = connectedInput.copy(numeric = connectedInput.numeric + ("0142" to 12.5))
        val tiles6 = CarTiles.build(differentBattery)
        assertNotEquals("Battery tile key should change", tiles1[5].key(), tiles6[5].key())

        // Different fuel -> fuel tile key changes
        val differentFuel = connectedInput.copy(numeric = connectedInput.numeric + ("012F" to 30.0))
        val tiles7 = CarTiles.build(differentFuel)
        assertNotEquals("Fuel tile key should change", tiles1[6].key(), tiles7[6].key())

        // Recording false -> distance and trip_time keys change
        val notRecording = connectedInput.copy(recording = false)
        val tiles8 = CarTiles.build(notRecording)
        assertNotEquals("Distance tile key should change", tiles1[2].key(), tiles8[2].key())
        assertNotEquals("Trip time tile key should change", tiles1[7].key(), tiles8[7].key())
    }

    @Test
    fun `mileage uses display fields from RealtimeEconomySnapshot`() {
        // Verify the mileage tile uses the display strings
        val tiles = CarTiles.build(connectedInput)
        val mileageTile = tiles[1]

        // Details contain trip average
        assertTrue("Details contain trip average", mileageTile.details.any { it.first == "Trip average" && it.second == "14.3 km/L" })
        // Burning is not there anymore
        assertFalse("Details contain burning", mileageTile.details.any { it.first == "Burning" })
    }

    @Test
    fun `trip time formatting - under 60 min and over 60 min`() {
        // Under 60 min
        val shortTrip = connectedInput.copy(
            trip = connectedInput.trip.copy(tripDurationSec = 1800) // 30 min
        )
        val tiles = CarTiles.build(shortTrip)
        assertEquals("30", tiles[7].value)
        assertEquals("min", tiles[7].unit)

        // Over 60 min (1h 30m)
        val longTrip = connectedInput.copy(
            trip = connectedInput.trip.copy(tripDurationSec = 5400) // 90 min
        )
        val tiles2 = CarTiles.build(longTrip)
        assertEquals("1:30", tiles2[7].value)
        assertEquals("h : min", tiles2[7].unit)

        // Exactly 60 min
        val hourTrip = connectedInput.copy(
            trip = connectedInput.trip.copy(tripDurationSec = 3600) // 60 min
        )
        val tiles3 = CarTiles.build(hourTrip)
        assertEquals("1:00", tiles3[7].value)
        assertEquals("h : min", tiles3[7].unit)
    }

    @Test
    fun `distance formatting uses 1 decimal`() {
        val tiles = CarTiles.build(connectedInput)
        val distTile = tiles[2]
        assertEquals("50.0", distTile.value)
        assertEquals("50.0 km", distTile.details[0].second)
    }

    @Test
    fun `never shows 0 for unknown - always --`() {
        // Ensure no tile ever shows "0" when data is missing
        val disconnected = connectedInput.copy(connected = false)
        val tiles = CarTiles.build(disconnected)

        for (tile in tiles) {
            // None should have value "0" or "0.0"
            assertFalse("Tile ${tile.id} should not show 0 for unknown", tile.value == "0" || tile.value == "0.0")
            // UNKNOWN level tiles should have --
            if (tile.level == CarTiles.Level.UNKNOWN) {
                assertEquals("--", tile.value)
            }
        }
    }
}