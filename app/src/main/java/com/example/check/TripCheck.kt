package com.example.check

import com.example.data.CsvExporter
import com.example.data.RecordTime
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.abs

/**
 * Checks one saved trip for the faults seen on real drives: files cut off, readings missing or
 * doubled, values logged too rarely, implausible fuel or distance.
 *
 * Read only. Files are streamed, so a long trip costs no memory. The result holds check results
 * only: no position, account, VIN, date or trip data, because it may be sent to a public place.
 */
object TripCheck {

    data class Result(
        val tripId: String,
        val problems: List<String>,
        /** Measured figures, also for good trips. */
        val facts: List<String>
    )

    const val DOUBLED = "readings are doubled in the database"

    /** Every value was read about every 5.9 s in 1.0.965; the owner's model needs at least that. */
    private const val MAX_TYPICAL_INTERVAL_S = 8.0
    private const val MAX_END_DIFFERENCE_S = 60L
    private const val LONG_GAP_S = 60L
    /** No value is read again this soon; a raw-log copy of a reading differs by less. */
    private const val REPEAT_MS = 50L

    private val WATCHED = linkedMapOf(
        "0D" to "speed", "0C" to "rpm", "9D" to "fuel rate", "42" to "voltage", "0B" to "boost pressure",
        "04" to "engine load", "05" to "coolant", "2F" to "fuel level", "A6" to "odometer"
    )

    /** @param storedReadings rows of this trip in the app's database, or null when not known. */
    fun check(tripDir: File, tripId: String, storedReadings: Int?): Result {
        val problems = mutableListOf<String>()
        val facts = mutableListOf<String>()
        val tx = File(tripDir, "${tripId}_transactions.csv")
        if (!tx.isFile || tx.length() == 0L) return Result(tripId, listOf("transactions file is missing"), facts)
        if (!endsWith(tx, '\n')) problems += "transactions file is cut off"

        var rows = 0
        var damaged = 0
        var backwards = 0
        var repeated = 0
        val lastSame = HashMap<String, Long>()
        val jumps = mutableListOf<String>()
        var before = 0L
        var first = 0L
        var last = 0L
        var lastAnswer = 0L
        var longestGap = 0L
        var gaps = 0
        val times = HashMap<String, MutableList<Long>>()
        var speedKm = 0.0
        var fuelG = 0.0
        var speedAt: Pair<Long, Double>? = null
        var fuelAt: Pair<Long, Double>? = null
        var odoFirst: Double? = null
        var odoLast: Double? = null
        tx.useLines { lines ->
            for (line in lines.drop(1)) {
                if (line.isBlank()) continue
                val p = CsvExporter.splitCsvLine(line)
                val t = p.getOrNull(1)?.let { RecordTime.parseMillis(it) }
                // Adapter message such as "NO CAN FRAMES": a whole row without time or value.
                if (t == null && p.size >= 15 && p[11].isBlank()) continue
                rows++
                if (p.size < 15 || t == null) { damaged++; continue }
                if (first == 0L) first = t
                if (t < last) backwards++
                if (before - t > 1000) jumps += "back ${minutes((before - t) / 1000)} at minute ${(before - first) / 60_000}"
                before = t
                last = maxOf(last, t)
                val value = p[11].toDoubleOrNull()
                if (p[3] != "RX" || p[11].isBlank()) continue
                // The same answer of the same computer again at once: the reading is stored twice.
                val same = lastSame.put(p[4] + p[6], t)
                if (same != null && abs(t - same) <= REPEAT_MS) { repeated++; continue }
                if (value == null) continue
                if (lastAnswer > 0 && t - lastAnswer > 15_000) gaps++
                if (lastAnswer > 0) longestGap = maxOf(longestGap, t - lastAnswer)
                lastAnswer = t
                // The gearbox computer answers some values too; one source per value.
                if (p[4] == "7E9") continue
                val pid = p[8].uppercase()
                if (pid in WATCHED) times.getOrPut(pid) { mutableListOf() }.add(t)
                when (pid) {
                    "0D" -> { speedAt?.let { (t0, v) -> speedKm += v * (t - t0).coerceIn(0, 15_000) / 3_600_000.0 }; speedAt = t to value }
                    "9D" -> { fuelAt?.let { (t0, v) -> fuelG += v * (t - t0).coerceIn(0, 15_000) / 1000.0 }; fuelAt = t to value }
                    "A6" -> { if (odoFirst == null) odoFirst = value; odoLast = value }
                }
            }
        }
        facts += "$rows rows, ${(last - first) / 60_000} min"
        if (rows == 0) problems += "transactions file has no readings"
        if (damaged > 0) problems += "$damaged damaged rows"
        if (repeated > 0) problems += "$repeated readings are in the trip twice"
        if (backwards > 0) problems += "$backwards rows are out of time order"
        if (jumps.isNotEmpty()) facts += "time jumps ${jumps.size} times: " + jumps.take(5).joinToString()
        // Breaks, distance and fuel are added up in file order, so they mean nothing after a jump.
        val ordered = jumps.isEmpty()

        val samples = File(tripDir, "${tripId}_samples.csv")
        if (!samples.isFile || samples.length() == 0L) {
            problems += "samples file is missing"
        } else {
            if (!endsWith(samples, '\n')) problems += "samples file is cut off"
            var samplesEnd = 0L
            samples.useLines { lines ->
                for (line in lines.drop(1)) RecordTime.parseMillis(line.substringBefore(','))?.let { samplesEnd = maxOf(samplesEnd, it) }
            }
            val early = (last - samplesEnd) / 1000
            if (early > MAX_END_DIFFERENCE_S) {
                problems += if (samplesEnd == 0L) "samples file has no readings" else "samples file ends ${minutes(early)} before the trip"
            }
        }
        val json = File(tripDir, "$tripId.json")
        if (!json.isFile) problems += "JSON file is missing" else if (!endsWith(json, '}')) problems += "JSON file is cut off"
        val bundle = File(tripDir, "${tripId}_bundle.zip")
        if (bundle.isFile && runCatching { ZipFile(bundle).use { it.size() } }.getOrDefault(0) == 0) problems += "trip bundle is damaged"

        when {
            storedReadings == null || rows == 0 -> Unit
            storedReadings == 0 -> problems += "no readings in the database"
            storedReadings > rows * 1.5 -> problems += "$DOUBLED ($storedReadings for $rows rows)"
        }

        if (ordered && gaps > 0) facts += "$gaps gaps over 15 s, longest ${minutes(longestGap / 1000)}"
        if (ordered && longestGap / 1000 > LONG_GAP_S) problems += "no data for ${minutes(longestGap / 1000)}"

        val typical = times.filterValues { it.size >= 20 }.mapValues { (_, t) ->
            t.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] } / 1000.0
        }
        if (typical.isNotEmpty()) {
            facts += "read every: " + WATCHED.keys.filter { it in typical }.joinToString { "${WATCHED[it]} ${one(typical.getValue(it))} s" }
        }
        typical.filterValues { it > MAX_TYPICAL_INTERVAL_S }.forEach { (pid, s) ->
            problems += "${WATCHED[pid]} is logged only every ${one(s)} s"
        }

        val odoKm = odoFirst?.let { a -> odoLast?.let { b -> b - a } }
        val litres = fuelG / com.example.engine.PowertrainModel.FUEL_DENSITY_G_PER_L
        if (ordered && odoKm != null && odoKm > 5.0) {
            if (speedKm > 0 && longestGap / 1000 <= LONG_GAP_S && abs(speedKm - odoKm) > odoKm * 0.1) {
                problems += "distance from speed and odometer differ by ${(abs(speedKm - odoKm) / odoKm * 100).toInt()} %"
            }
            if (litres > 0.1 && longestGap / 1000 <= LONG_GAP_S) {
                val kmL = odoKm / litres
                facts += "${one(kmL)} km/L"
                if (kmL !in 4.0..35.0) problems += "${one(kmL)} km/L is not plausible"
            }
        }
        return Result(tripId, problems, facts)
    }

    private fun one(v: Double) = String.format(Locale.US, "%.1f", v)
    private fun minutes(seconds: Long) = if (seconds < 120) "$seconds s" else "${seconds / 60} min"

    /** Last character that is not a space or line break, or the line break itself when asked for it. */
    private fun endsWith(file: File, expected: Char): Boolean = RandomAccessFile(file, "r").use { f ->
        var pos = f.length() - 1
        while (pos >= 0) {
            f.seek(pos--)
            val c = f.read().toChar()
            if (c == expected) return true
            if (!c.isWhitespace()) return false
        }
        false
    }
}
