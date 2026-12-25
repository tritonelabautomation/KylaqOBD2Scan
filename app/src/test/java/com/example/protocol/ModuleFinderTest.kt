package com.example.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleFinderTest {

    private fun find(answers: Map<String, List<String>>, asked: MutableList<String> = mutableListOf()) = runBlocking {
        ModuleFinder.find { h, _, c -> asked += "$h $c"; answers["$h $c"] ?: listOf("NO DATA") }
    }

    @Test fun answeringUnitsAreNamedAndSilentOnesAreNotAskedFurther() {
        val asked = mutableListOf<String>()
        val found = find(mapOf(
            "714 22 F1 87" to listOf("77E100E62F18735513039", "77E2132303738304120AA"),
            "714 22 22 D1" to listOf("77E056222D11F98AAAA"),
            "714 22 22 4D" to listOf("77E037F2231AAAAAAAA"),
            "713 22 F1 87" to listOf("77D037F2231AAAAAAAA")
        ), asked)
        val cluster = found.first { it.module.header == "714" }
        assertTrue(cluster.answered)
        assertEquals("part 5Q0920780A, engine speed (22D1): 1F 98, light sensor (224D): refused 31", cluster.detail)
        assertEquals("answers, but refuses its part number (31)", found.first { it.module.header == "713" }.detail)
        assertEquals(setOf("714", "713"), found.filter { it.answered }.map { it.module.header }.toSet())
        assertEquals(1, asked.count { it.startsWith("746") })
    }

    @Test fun anAnswerOfAnotherUnitIsNotTaken() {
        assertEquals(ModuleFinder.Silent, ModuleFinder.readAnswer(listOf("7E8037F2231AAAAAAAA"), "77E", "F187"))
    }

    @Test fun onlyAllowedReadRequestsAreSentAndTheAirbagIsLeftAlone() {
        val asked = mutableListOf<String>()
        find(ModuleFinder.MODULES.associate { "${it.header} 22 F1 87" to listOf("${it.rxId}037F2231AAAAAAAA") }, asked)
        for (c in asked) assertEquals(c, ValidationResult.Allowed, SafetyValidator.validateCommand(c.substringAfter(' ')))
        for (m in ModuleFinder.MODULES) {
            assertEquals(ValidationResult.Allowed, SafetyValidator.validateCommand("ATSH ${m.header}"))
            assertEquals(ValidationResult.Allowed, SafetyValidator.validateCommand("ATCRA ${m.rxId}"))
        }
        assertTrue(ModuleFinder.MODULES.none { it.header == "715" })
    }
}
