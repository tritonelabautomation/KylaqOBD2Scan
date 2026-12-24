package com.example.data

import java.io.File
import kotlin.math.roundToLong

/**
 * Compares every reading of a separate trip with the merged trip it may belong to: same instant, direction,
 * ECU, request, answer, value and status. Read only. A reading that occurs twice must be there twice.
 *
 * Both files are streamed; only one hash per reading of the SEPARATE trip is held in memory.
 */
object MergedLegVerifier {
    data class Result(
        val readings: Int,
        val missing: Int,
        val firstMissing: String? = null,
        /** Rows of the separate trip too damaged to compare. */
        val unreadable: Int = 0,
        /** Data that exists only with the separate trip and is lost when it is deleted. */
        val onlyInLeg: List<String> = emptyList(),
        val error: String? = null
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
        var firstMissing: String? = null
        if (open.isNotEmpty()) forEachRow(legTx) { p ->
            if (firstMissing == null) key(p)?.let { if (hash(it) in open) firstMissing = p[1] }
        }
        return Result(readings, open.values.sum(), firstMissing, unreadable, onlyInLeg)
    }

    private inline fun forEachRow(file: File, action: (List<String>) -> Unit) = file.useLines { lines ->
        lines.drop(1).forEach { if (it.isNotBlank()) action(CsvExporter.splitCsvLine(it)) }
    }

    /** Adapter noise such as "NO CAN FRAMES": a whole row with neither a valid time nor a value holds no reading. */
    private fun isNoise(p: List<String>) = p.size >= 14 && p[11].isBlank()

    /** Session id and the monotonic column are left out: merging rewrites both. */
    private fun key(p: List<String>): String? {
        if (p.size < 14) return null
        val instant = SessionRecoveryPolicy.wallEpochMs(p[1], p[2].toLongOrNull() ?: 0L)
        if (instant <= 0L) return null
        val number = p[11].toDoubleOrNull()?.takeIf { it.isFinite() }
        val value = if (number != null) (number * 1000).roundToLong().toString() else p[11]
        return listOf(instant.toString(), p[3], p[4], p[5], p[6], p[7], p[8], p[10], value, p[13]).joinToString("|")
    }

    /** FNV-1a, 64 bit. */
    private fun hash(s: String): Long {
        var h = -3750763034362895579L
        for (c in s) { h = h xor c.code.toLong(); h *= 1099511628211L }
        return h
    }
}
