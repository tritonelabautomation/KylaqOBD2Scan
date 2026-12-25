package com.example.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J1979 readiness monitors. The bit layout here is the standard's: warning light in bit 7 of byte A,
 * and a SET bit in the upper half of B or in D means the test is NOT complete.
 */
class ReadinessMonitorsTest {

    @Test
    fun aFullyRunCarIsReadyAndCountsItsFittedMonitors() {
        val s = ReadinessMonitors.decode(0x00, 0x07, 0xE5, 0x00)
        assertFalse(s.milOn)
        assertEquals(0, s.confirmedDtcCount)
        assertTrue(s.ready)
        assertEquals(8, s.supportedCount)
        assertEquals(
            listOf("Heated catalyst", "Secondary air", "Particulate filter / A/C refrigerant"),
            s.monitors.filter { !it.supported }.map { it.name }
        )
    }

    @Test
    fun oneUnfinishedMonitorBlocksReadyButNotTheOthers() {
        val s = ReadinessMonitors.decode(0x00, 0x07, 0xE5, 0x04)
        assertFalse(s.ready)
        assertEquals(listOf("Evaporative system"), s.monitors.filter { it.supported && !it.complete }.map { it.name })
        assertEquals(listOf("Misfire"), ReadinessMonitors.decode(0, 0x17, 0xE5, 0).monitors.filter { it.supported && !it.complete }.map { it.name })
    }

    @Test
    fun anUnfittedMonitorNeverBlocksReady() {
        assertTrue(ReadinessMonitors.decode(0x00, 0x07, 0xE5, 0x02).ready)
    }

    @Test
    fun milAndDtcCountComeFromByteA() {
        val s = ReadinessMonitors.decode(0x83, 0x07, 0xE5, 0x00)
        assertTrue(s.milOn)
        assertEquals(3, s.confirmedDtcCount)
        assertFalse(s.ready)
        assertFalse(ReadinessMonitors.decode(0x01, 0x07, 0xE5, 0x00).milOn)
    }

    @Test
    fun answersAreReadAsTheAdapterReallySendsThem() {
        // Headers on, spaces off: the app's own adapter setup.
        assertEquals(8, ReadinessMonitors.fromResponse(listOf("7E80641010007E500AA"), 0x01)!!.supportedCount)
        assertNotNull(ReadinessMonitors.fromResponse(listOf("7E8 06 41 41 00 07 E5 04"), 0x41))
        assertNull(ReadinessMonitors.fromResponse(listOf("7E80641010007E500AA"), 0x41))
        assertNull(ReadinessMonitors.fromResponse(listOf("NO DATA"), 0x41))
        assertNull(ReadinessMonitors.fromResponse(listOf("7E8037F0111"), 0x01))
        assertNull(ReadinessMonitors.fromResponse(emptyList(), 0x01))
    }
}
