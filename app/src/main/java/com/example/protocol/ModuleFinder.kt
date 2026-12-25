package com.example.protocol

/**
 * Finds out which control units of the car answer, and asks those for a few extra values.
 *
 * The addresses are the published ones of the Volkswagen MQB cars (compared with the OpenMQB and
 * MQB-sniffer projects). None is confirmed for the Kylaq yet: that is what this check is for.
 * Everything is a plain read request (service 22). The airbag unit is left alone on purpose.
 */
object ModuleFinder {

    data class Module(val header: String, val rxId: String, val name: String)

    val MODULES = listOf(
        Module("7E0", "7E8", "Engine"),
        Module("7E1", "7E9", "Gearbox"),
        Module("713", "77D", "Brakes"),
        Module("714", "77E", "Instrument cluster"),
        Module("710", "77A", "Gateway"),
        Module("70E", "778", "Body electronics"),
        Module("746", "7B0", "Air conditioning"),
        Module("712", "77C", "Steering assistance"),
        Module("70C", "776", "Steering column"),
        Module("773", "7DD", "Infotainment")
    )

    /** Values seen on another MQB car (Golf 7). Shown raw until the Kylaq is known to use them too. */
    private val TRIALS = mapOf(
        "714" to listOf("22D1" to "engine speed", "224D" to "light sensor"),
        "7E1" to listOf("3815" to "selector lever", "3816" to "gear")
    )

    sealed interface Answer
    data class Data(val bytes: List<Int>) : Answer
    data class Refused(val code: String) : Answer
    data object Silent : Answer

    data class Found(val module: Module, val answered: Boolean, val detail: String)

    fun readAnswer(lines: List<String>, rxId: String, did: String): Answer {
        val hi = did.take(2).toInt(16)
        val lo = did.drop(2).toInt(16)
        val messages = IsoTpParser.reassembleLines(lines).filter { it.canId == null || it.canId.equals(rxId, ignoreCase = true) }.map { it.reconstructedBytes }
        messages.firstOrNull { it.size > 3 && it[0] == 0x62 && it[1] == hi && it[2] == lo }?.let { return Data(it.drop(3)) }
        messages.firstOrNull { it.size >= 3 && it[0] == 0x7F && it[1] == 0x22 }?.let { return Refused("%02X".format(it[2])) }
        return Silent
    }

    /** [ask] sends one request to one control unit and returns the adapter's answer lines. */
    suspend fun find(ask: suspend (header: String, rxId: String, command: String) -> List<String>): List<Found> = MODULES.map { m ->
        suspend fun read(did: String) = readAnswer(ask(m.header, m.rxId, "22 ${did.take(2)} ${did.drop(2)}"), m.rxId, did)
        val part = read("F187")
        if (part == Silent) return@map Found(m, false, "")
        val facts = mutableListOf<String>()
        fun text(a: Answer) = (a as? Data)?.bytes?.filter { it in 32..126 }?.map { it.toChar() }?.joinToString("")?.trim().orEmpty()
        text(part).takeIf { it.isNotEmpty() }?.let { facts += "part $it" }
        text(read("F189")).takeIf { it.isNotEmpty() }?.let { facts += "software $it" }
        for ((did, label) in TRIALS[m.header].orEmpty()) {
            facts += "$label ($did): " + when (val a = read(did)) {
                is Data -> a.bytes.joinToString(" ") { "%02X".format(it) }
                is Refused -> "refused ${a.code}"
                Silent -> "no answer"
            }
        }
        if (part is Refused) facts.add(0, "answers, but refuses its part number (${part.code})")
        Found(m, true, facts.joinToString(", "))
    }
}
