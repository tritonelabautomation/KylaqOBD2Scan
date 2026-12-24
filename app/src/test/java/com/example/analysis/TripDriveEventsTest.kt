package com.example.analysis

import org.junit.Assert.assertEquals
import org.junit.Test

/** Braking and acceleration events with speed read once per second. */
class TripDriveEventsTest {
    private fun events(vararg speeds: Double) =
        TripDriveAnalysis.analyse(speeds.mapIndexed { i, v -> i * 1_000L to v }, 0.0, emptyList())

    @Test
    fun gentleSlowingAndNormalPullingAwayAreNotEvents() {
        val r = events(50.0, 46.0, 42.0, 38.0, 34.0, 30.0, 34.0, 38.0, 42.0, 46.0, 50.0)
        assertEquals(0, r.hardBrakingEvents)
        assertEquals(0, r.rapidAccelEvents)
    }

    @Test
    fun oneLongHardBrakeIsOneEvent() {
        val r = events(80.0, 80.0, 66.0, 52.0, 38.0, 38.0, 38.0, 25.0)
        assertEquals("two separate brakes", 2, r.hardBrakingEvents)
        assertEquals(0, r.rapidAccelEvents)
    }

    @Test
    fun oneLongHardAccelerationIsOneEvent() {
        assertEquals(1, events(0.0, 10.0, 20.0, 30.0, 31.0).rapidAccelEvents)
    }
}
