package com.example.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStatusTest {
    private val t = AlertRules.Thresholds()

    @Test fun coolantWordFollowsTheValue() {
        assertEquals("No data", LiveStatus.coolant(null, 800.0, t).text)
        assertEquals("Cold", LiveStatus.coolant(30.0, 0.0, t).text)
        assertEquals("Cold", LiveStatus.coolant(30.0, null, t).text)
        assertEquals("Warming up", LiveStatus.coolant(69.9, 800.0, t).text)
        assertEquals("Normal", LiveStatus.coolant(70.0, 800.0, t).text)
        assertEquals("Hot", LiveStatus.coolant(105.0, 800.0, t).text)
        assertTrue(LiveStatus.coolant(105.0, 0.0, t).warning)
    }

    @Test fun rpmAndVoltageWordsFollowTheValue() {
        assertEquals("Engine off", LiveStatus.rpm(0.0, t).text)
        assertEquals("Running", LiveStatus.rpm(800.0, t).text)
        assertEquals("High", LiveStatus.rpm(5500.0, t).text)
        assertEquals("Engine off", LiveStatus.voltage(12.3, 0.0, t).text)
        assertFalse(LiveStatus.voltage(12.3, null, t).warning)
        assertEquals("Low", LiveStatus.voltage(12.3, 800.0, t).text)
        assertEquals("OK", LiveStatus.voltage(14.1, 800.0, t).text)
        assertEquals("High", LiveStatus.voltage(15.6, 800.0, t).text)
        assertEquals("No data", LiveStatus.voltage(null, null, t).text)
    }
}
