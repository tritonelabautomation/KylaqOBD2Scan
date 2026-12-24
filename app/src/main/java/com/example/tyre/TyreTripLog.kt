package com.example.tyre

import com.example.data.AtomicFiles
import com.example.data.RecordTime
import java.io.File

enum class TyrePosition(val code: String, val label: String) {
    FRONT_LEFT("FL", "Front left"),
    FRONT_RIGHT("FR", "Front right"),
    REAR_LEFT("RL", "Rear left"),
    REAR_RIGHT("RR", "Rear right"),
    SPARE("SPARE", "Spare");

    companion object {
        fun of(code: String?): TyrePosition? = entries.firstOrNull { it.code == code }
    }
}

/** Which sensor sits where, as one settings value: `56bae1=FL;0a541a=SPARE`. */
object TyrePositions {
    fun decode(text: String?): Map<String, TyrePosition> = text.orEmpty().split(';').mapNotNull { part ->
        val position = TyrePosition.of(part.substringAfter('=', "")) ?: return@mapNotNull null
        part.substringBefore('=').takeIf { it.isNotBlank() }?.let { it to position }
    }.toMap()

    fun encode(positions: Map<String, TyrePosition>): String = positions.entries.joinToString(";") { "${it.key}=${it.value.code}" }

    /** One place holds one sensor: whichever had [position] before loses it. Null clears the sensor's place. */
    fun assign(positions: Map<String, TyrePosition>, sensorId: String, position: TyrePosition?): Map<String, TyrePosition> {
        val others = positions.filter { it.key != sensorId && it.value != position }
        return if (position == null) others else others + (sensorId to position)
    }
}

/** The tyre file of a trip, `<id>_tyres.csv`. Separate, so the OBD files of a trip stay as they are. */
object TyreTripLog {
    const val SUFFIX = "_tyres.csv"
    const val HEADER = "timestamp,sensor_id,position,pressure_psi,temperature_c"

    data class Row(val timeMs: Long, val sensorId: String, val position: TyrePosition?, val psi: Int, val celsius: Int?)

    /** First and last reading of one tyre in a trip. */
    data class Tyre(val sensorId: String, val position: TyrePosition?, val first: Row, val last: Row, val startCelsius: Int?, val endCelsius: Int?)

    fun toCsv(row: Row): String =
        "${RecordTime.stamp(row.timeMs)},${row.sensorId},${row.position?.code.orEmpty()},${row.psi},${row.celsius ?: ""}"

    /** A line cut off by a kill is skipped, the rest is kept. */
    fun parse(line: String): Row? {
        val c = line.trim().split(',')
        if (c.size != 5) return null
        val time = RecordTime.parseMillis(c[0]) ?: return null
        return Row(time, c[1].ifBlank { return null }, TyrePosition.of(c[2]), c[3].toIntOrNull() ?: return null, c[4].toIntOrNull())
    }

    fun read(file: File): List<Row> = if (!file.isFile) emptyList() else file.useLines { lines -> lines.mapNotNull(::parse).toList() }

    /**
     * @param now places as set today, used only for a sensor that had no place yet during the trip.
     */
    fun summarise(rows: List<Row>, now: Map<String, TyrePosition>): List<Tyre> =
        rows.groupBy { it.sensorId }.map { (id, all) ->
            val sorted = all.sortedBy { it.timeMs }
            val warm = sorted.mapNotNull { it.celsius }
            Tyre(id, sorted.lastOrNull { it.position != null }?.position ?: now[id], sorted.first(), sorted.last(), warm.firstOrNull(), warm.lastOrNull())
        }.sortedWith(compareBy({ it.position?.ordinal ?: Int.MAX_VALUE }, { it.sensorId }))

    /** Puts the tyre files of merged trips into one, in time order. Writes nothing when there are no readings. */
    fun combine(sources: List<File>, dest: File) {
        val rows = sources.flatMap(::read).distinct().sortedBy { it.timeMs }
        if (rows.isEmpty()) return
        AtomicFiles.write(dest) { it.writeText((listOf(HEADER) + rows.map(::toCsv)).joinToString("\n", postfix = "\n")) }
    }
}

/** Decides which broadcasts are saved: every change, and otherwise one per minute and sensor. */
class TyreRowFilter {
    private val saved = HashMap<String, Pair<TyreReading, Long>>()

    fun isDue(reading: TyreReading, heardMs: Long): Boolean {
        val old = saved[reading.sensorId]
        if (old != null && (heardMs <= old.second || (old.first == reading && heardMs - old.second < REPEAT_MS))) return false
        saved[reading.sensorId] = reading to heardMs
        return true
    }

    private companion object { const val REPEAT_MS = 60_000L }
}
