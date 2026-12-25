package com.example.protocol

/**
 * Reads fault codes with the three standard requests every car must answer: stored (03), pending (07)
 * and permanent (0A). Each control unit's answer is kept apart, so "no codes" is only ever said by a
 * control unit that really answered.
 */
object FaultCodeReader {

    enum class Kind(val mode: Int, val status: String, val label: String) {
        STORED(0x03, "CONFIRMED", "Stored"),
        PENDING(0x07, "PENDING", "Pending"),
        PERMANENT(0x0A, "PERMANENT", "Permanent")
    }

    enum class Answer { ANSWERED, REFUSED, NO_ANSWER }

    data class Module(val header: String, val rxId: String, val name: String)

    val MODULES = listOf(Module("7E0", "7E8", "Engine"), Module("7E1", "7E9", "Gearbox"))

    data class Reading(val module: Module, val kind: Kind, val answer: Answer, val codes: List<String>)

    data class Report(val atMs: Long, val readings: List<Reading>) {
        val engineAnswered: Boolean
            get() = readings.any { it.module.header == "7E0" && it.kind == Kind.STORED && it.answer == Answer.ANSWERED }

        fun codes(kind: Kind): List<String> = readings.filter { it.kind == kind }.flatMap { it.codes }.distinct()
    }

    /** [ask] sends one request to one control unit and returns the adapter's answer lines. */
    suspend fun read(
        nowMs: Long,
        ask: suspend (header: String, rxId: String, command: String, timeoutMs: Long) -> List<String>
    ): Report {
        val out = mutableListOf<Reading>()
        for (m in MODULES) {
            var silent = false
            for (kind in Kind.entries) {
                val command = "%02X".format(kind.mode)
                var got = Answer.NO_ANSWER to emptyList<String>()
                if (!silent) {
                    got = readAnswer(ask(m.header, m.rxId, command, 4000L), m.rxId, kind)
                    // One lost answer is normal on Bluetooth: ask once more before giving up on this unit.
                    if (got.first == Answer.NO_ANSWER) got = readAnswer(ask(m.header, m.rxId, command, 4000L), m.rxId, kind)
                    if (kind == Kind.STORED && got.first == Answer.NO_ANSWER) silent = true
                }
                out += Reading(m, kind, got.first, got.second)
            }
        }
        return Report(nowMs, out)
    }

    fun readAnswer(lines: List<String>, rxId: String, kind: Kind): Pair<Answer, List<String>> {
        val messages = IsoTpParser.reassembleLines(lines).filter { it.canId == null || it.canId.equals(rxId, ignoreCase = true) }
        val positive = messages.filter { it.reconstructedBytes.firstOrNull() == kind.mode + 0x40 }
        val codes = positive.flatMap { DtcDecoder.extractDtcs(it.reconstructedPayloadHex, kind.mode) }.distinct()
        return when {
            // A cut-off answer may still name codes, but it can never prove that there are none.
            codes.isNotEmpty() || positive.any { it.isComplete && !it.isMalformed } -> Answer.ANSWERED to codes
            messages.any { it.reconstructedBytes.take(2) == listOf(0x7F, kind.mode) } -> Answer.REFUSED to emptyList()
            else -> Answer.NO_ANSWER to emptyList()
        }
    }
}
