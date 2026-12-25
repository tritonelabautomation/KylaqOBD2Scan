package com.example.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineTestReaderTest {

    private fun read(answers: Map<String, List<String>>, asked: MutableList<String> = mutableListOf()) = runBlocking {
        EngineTestReader.read(1L) { c -> asked += c; answers[c] ?: listOf("NO DATA") }
    }

    /** One payload as the adapter sends it: headers on, spaces off. */
    private fun frames(vararg bytes: Int): List<String> {
        val hex = bytes.map { "%02X".format(it) }
        if (hex.size <= 7) return listOf("7E8%02X".format(hex.size) + hex.joinToString(""))
        val out = mutableListOf("7E81%03X".format(hex.size) + hex.take(6).joinToString(""))
        hex.drop(6).chunked(7).forEachIndexed { i, c -> out += "7E82%X".format((i + 1) % 16) + c.joinToString("").padEnd(14, 'A') }
        return out
    }

    @Test fun listedMonitorsAreReadAndJudged() {
        val r = read(mapOf(
            "0600" to frames(0x46, 0x00, 0x80, 0, 0, 0x01),
            "0620" to frames(0x46, 0x20, 0x80, 0, 0, 0),
            "0601" to frames(0x46, 0x01, 0x81, 0x0A, 0x03, 0x00, 0x02, 0x00, 0x04, 0x00),
            "0621" to frames(0x46, 0x21, 0x83, 0x84, 0xFF, 0xF0, 0xFF, 0xF8, 0x00, 0x10, 0x21, 0x84, 0x01, 0, 0, 0, 0, 0, 0)
        ))
        assertTrue(r.answered)
        assertEquals(listOf("Oxygen sensor 1", "Catalyst", "Catalyst"), r.tests.map { it.name })
        assertTrue(r.tests[0].passed)
        assertEquals(0x300, r.tests[0].value)
        // Signed scaling: -16 is below the limit of -8.
        assertEquals(-16, r.tests[1].value)
        assertFalse(r.tests[1].passed)
        assertTrue(r.tests[2].notRun)
        assertNull(r.frozenCode)
    }

    @Test fun frozenValuesAreReadOnlyWhenACodeIsStored() {
        val asked = mutableListOf<String>()
        val none = read(mapOf("0600" to frames(0x46, 0, 0, 0, 0, 0), "020200" to frames(0x42, 0x02, 0, 0, 0)), asked)
        assertNull(none.frozenCode)
        assertEquals(listOf("0600", "020200"), asked)

        val r = read(mapOf(
            "020200" to frames(0x42, 0x02, 0, 0x01, 0x71),
            "020C00" to frames(0x42, 0x0C, 0, 0x1F, 0x40), "020500" to frames(0x42, 0x05, 0, 130),
            "020600" to frames(0x42, 0x06, 0, 160)
        ))
        assertEquals("P0171", r.frozenCode)
        assertEquals(listOf("2000 rpm", "90 \u00B0C", "+25.0 %"), r.frozen.map { it.text })
    }

    @Test fun aSilentEngineIsReportedAsSilent() {
        val asked = mutableListOf<String>()
        assertFalse(read(emptyMap(), asked).answered)
        assertEquals(4, asked.size)
    }

    @Test fun everyRequestPassesTheSafetyCheck() {
        for (c in listOf("0600", "06A2", "020200", "020C00")) assertEquals(ValidationResult.Allowed, SafetyValidator.validateCommand(c))
    }
}
