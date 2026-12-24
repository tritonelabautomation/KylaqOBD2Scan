package com.example.data

import java.io.File
import kotlin.math.roundToLong

/**
 * Compares every reading of a separate trip with the merged trip it may belong to: same instant, direction,
 * ECU, request, answer, value and status. Read only. A reading that occurs twice must be there twice.
 *
 * A trip rebuilt from the raw adapter log has slightly other times: the raw log and the live recording stamp the
 * same answer a few ms apart (99.6-99.8 % within 50 ms on the drives of October 2026). Answers without an exact
 * match are therefore compared once more by ECU, answer, value and status, at most [TOLERANCE_MS] apart.
 *
 * Both files are streamed; only a hash and a time per reading of the SEPARATE trip are held in memory.
 */
object MergedLegVerifier {
    const val TOLERANCE_MS = 50L

    data class Result(
        val readings: Int,
        val missing: Int,
        val firstMissing: String? = null,
        /** Rows of the separate trip too damaged to compare. */
        val unreadable: Int = 0,
        /** Data that exists only with the separate trip and is lost when it is deleted. */
        val onlyInLeg: List<String> = emptyList(),
        val error: String? = null,
        /** Readings found with a time that differs by up to [TOLERANCE_MS]; they are not missing. */
        val closeInTime: Int = 0
    ) {
        val allReadingsInMerged: Boolean get() = error == null && readings > 0 && missing == 0 && unreadable == 0
    }

    /** Throws nothing: any problem is a result that does not allow deleting. */
    fun verify(legTx: File, mergedTx: File, onlyInLeg: List<String> = emptyList()): Result = try {
        when {
            !legTx.isFile -> Result(0, 0, onlyInLeg = onlyInLeg, error = "the separate trip has no readings file")
            !mergedTx.isFile -> Result(0, 0, onlyInLeg = onlyInLeg, error = "the merged trip has no readings file")
            legTx.canonicalPath == mergedTx.canonicalPath -> Result(0, 0, onlyInLeg = onlyInLeg, error = "both trips use the same file")
            else -> compare(legTx, mergedTx, onlyInLeg)
        }
    } catch (e: java.io.IOException) {
        Result(0, 0, onlyInLeg = onlyInLeg, error = "a file could not be read: ${e.message}")
    }

    private fun compare(legTx: File, mergedTx: File, onlyInLeg: List<String>): Result {
        val open = HashMap<Long, Int>()
        var readings = 0
        var unreadable = 0
        forEachRow(legTx) { p ->
            val k = key(p)
            if (k == null) { if (!isNoise(p)) unreadable++ } else { readings++; val h = hash(k); open[h] = (open[h] ?: 0) + 1 }
        }
        forEachRow(mergedTx) { p ->
            key(p)?.let { k -> val h = hash(k); open[h]?.let { n -> if (n == 1) open.remove(h) else open[h] = n - 1 } }
        }
        if (open.isEmpty()) return Result(readings, 0, null, unreadable, onlyInLeg)

        // Second comparison, only for answers without an exact match.
        val exact = HashMap<Long, Int>() // rows of the merged trip already used by the exact comparison
        val answers = HashMap<Long, MutableList<Long>>()
        var missing = 0
        var firstMissing = Long.MAX_VALUE
        forEachRow(legTx) { p ->
            val k = key(p) ?: return@forEachRow
            val h = hash(k)
            val n = open[h] ?: 0
            if (n == 0) { exact[h] = (exact[h] ?: 0) + 1; return@forEachRow }
            open[h] = n - 1
            val answer = answerKey(p)
            if (answer != null) answers.getOrPut(answer) { mutableListOf() }.add(instant(p))
            else { missing++; firstMissing = minOf(firstMissing, instant(p)) }
        }
        answers.values.forEach { it.sort() }
        var close = 0
        forEachRow(mergedTx) { p ->
            val h = hash(key(p) ?: return@forEachRow)
            val used = exact[h] ?: 0
            if (used > 0) { exact[h] = used - 1; return@forEachRow }
            val times = answers[answerKey(p) ?: return@forEachRow] ?: return@forEachRow
            val t = instant(p)
            val i = times.binarySearch(t - TOLERANCE_MS).let { if (it < 0) -it - 1 else it }
            if (i < times.size && times[i] <= t + TOLERANCE_MS) { times.removeAt(i); close++ }
        }
        answers.values.forEach { times -> missing += times.size; times.firstOrNull()?.let { firstMissing = minOf(firstMissing, it) } }
        return Result(
            readings, missing, if (missing > 0) RecordTime.stamp(firstMissing) else null, unreadable, onlyInLeg, closeInTime = close
        )
    }

    private fun instant(p: List<String>) = SessionRecoveryPolicy.wallEpochMs(p[1], p[2].toLongOrNull() ?: 0L)

    /** What the car answered, without the time; null for requests and errors, which the raw log rebuild does not hold. */
    private fun answerKey(p: List<String>): Long? =
        if (p[3] != "RX" || p[6].isBlank() || p[11].isBlank()) null
        else hash("${p[4]}|${p[6].replace(" ", "").uppercase()}|${value(p)}|${p[13]}")

    private inline fun forEachRow(file: File, action: (List<String>) -> Unit) = file.useLines { lines ->
        lines.drop(1).forEach { if (it.isNotBlank()) action(CsvExporter.splitCsvLine(it)) }
    }

    /** Adapter noise such as "NO CAN FRAMES": a whole row with neither a valid time nor a value holds no reading. */
    private fun isNoise(p: List<String>) = p.size >= 14 && p[11].isBlank()

    /** Session id and the monotonic column are left out: merging rewrites both. */
    private fun key(p: List<String>): String? {
        if (p.size < 14) return null
        val instant = instant(p)
        if (instant <= 0L) return null
        return listOf(instant.toString(), p[3], p[4], p[5], p[6], p[7], p[8], p[10], value(p), p[13]).joinToString("|")
    }

    private fun value(p: List<String>): String {
        val number = p[11].toDoubleOrNull()?.takeIf { it.isFinite() }
        return if (number != null) (number * 1000).roundToLong().toString() else p[11]
    }

    /** FNV-1a, 64 bit. */
    private fun hash(s: String): Long {
        var h = -3750763034362895579L
        for (c in s) { h = h xor c.code.toLong(); h *= 1099511628211L }
        return h
    }
}
