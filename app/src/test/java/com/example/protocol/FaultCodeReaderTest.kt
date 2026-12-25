package com.example.protocol

import com.example.protocol.FaultCodeReader.Answer
import com.example.protocol.FaultCodeReader.Kind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FaultCodeReaderTest {

    private fun read(answers: Map<String, List<String>>, asked: MutableList<String> = mutableListOf()) = runBlocking {
        FaultCodeReader.read(1L) { header, _, command, _ ->
            asked += "$header $command"
            answers["$header $command"] ?: listOf("NO DATA")
        }
    }

    @Test fun codesFromBothControlUnitsAreKeptApart() {
        val r = read(mapOf(
            "7E0 03" to listOf("7E8064302010401 08".replace(" ", "")),
            "7E0 07" to listOf("7E80247 00".replace(" ", "")),
            "7E0 0A" to listOf("7E8024A00"),
            "7E1 03" to listOf("7E9044301 0741".replace(" ", "")),
            "7E1 07" to listOf("7E9024700"), "7E1 0A" to listOf("7E9037F0A11")
        ))
        assertTrue(r.engineAnswered)
        assertEquals(listOf("P0104", "P0108", "P0741"), r.codes(Kind.STORED))
        assertEquals(listOf("P0741"), r.readings.first { it.module.name == "Gearbox" && it.kind == Kind.STORED }.codes)
        assertEquals(Answer.REFUSED, r.readings.last().answer)
        assertTrue(r.codes(Kind.PENDING).isEmpty())
    }

    @Test fun aSilentCarIsNeverCalledFaultFree() {
        val asked = mutableListOf<String>()
        val r = read(emptyMap(), asked)
        assertFalse(r.engineAnswered)
        assertTrue(r.readings.all { it.answer == Answer.NO_ANSWER })
        // Asked twice, then left alone: the pause in the recording stays short.
        assertEquals(listOf("7E0 03", "7E0 03", "7E1 03", "7E1 03"), asked)
    }

    @Test fun oneLostAnswerIsAskedAgain() {
        var first = true
        val r = runBlocking {
            FaultCodeReader.read(1L) { h, _, c, _ ->
                if (first) { first = false; emptyList() } else if (h == "7E0") listOf("7E802%02X00".format(c.toInt(16) + 0x40)) else listOf("NO DATA")
            }
        }
        assertTrue(r.engineAnswered)
        assertTrue(r.codes(Kind.STORED).isEmpty())
    }

    @Test fun longAnswersSpanningSeveralFramesAreComplete() {
        val lines = listOf("7E8100A430401040108", "7E821011301710000AA")
        assertEquals(Answer.ANSWERED to listOf("P0104", "P0108", "P0113", "P0171"), FaultCodeReader.readAnswer(lines, "7E8", Kind.STORED))
    }

    @Test fun theOtherControlUnitsAnswerIsNotTaken() {
        assertEquals(Answer.NO_ANSWER, FaultCodeReader.readAnswer(listOf("7E8024300"), "7E9", Kind.STORED).first)
    }

    @Test fun everyRequestPassesTheSafetyCheck() {
        for (k in Kind.entries) assertEquals(ValidationResult.Allowed, SafetyValidator.validateCommand("%02X".format(k.mode)))
    }
}
