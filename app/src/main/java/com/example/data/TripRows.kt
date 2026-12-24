package com.example.data

import com.example.analysis.SinceRefuelStats
import com.example.analysis.RefuelEventDetector
import com.example.analysis.TripFuelSummary
import com.example.model.SynchronizedSample
import com.example.model.TransactionRecord
import java.io.File

/**
 * Rows of one trip that can be read any number of times. A file is read row by row, so a trip of
 * 2,000 km needs no more memory than one of 2 km. A file that cannot be read to its end throws:
 * a part of a trip must never be taken for the whole trip.
 */
class TripRows<T> private constructor(
    @PublishedApi internal val list: List<T>?,
    @PublishedApi internal val file: File?,
    @PublishedApi internal val parse: (Sequence<String>) -> Sequence<T>
) {
    val size: Int by lazy { list?.size ?: read { rows -> rows.count() } }

    inline fun <R> read(block: (Sequence<T>) -> R): R {
        val f = file
        return when {
            list != null -> block(list.asSequence())
            f == null || !f.isFile -> block(emptySequence())
            else -> f.useLines { block(parse(it)) }
        }
    }

    fun <R> map(change: (T) -> R): TripRows<R> =
        if (list != null) of(list.map(change)) else TripRows(null, file) { parse(it).map(change) }

    companion object {
        fun <T> of(rows: List<T>): TripRows<T> = TripRows(rows, null) { emptySequence() }

        fun transactions(file: File): TripRows<TransactionRecord> =
            TripRows(null, file) { CsvExporter.transactionSequence(it) }

        fun samples(file: File): TripRows<SynchronizedSample> =
            TripRows(null, file) { CsvExporter.sampleSequence(file, it) }

        fun rawLog(file: File, toRow: (com.example.analysis.RawLogRecovery.Telemetry) -> TransactionRecord): TripRows<TransactionRecord> =
            TripRows(null, file) { com.example.analysis.RawLogRecovery.telemetrySequence(it, file.lastModified()).map(toRow) }

        /** The wide sample rows the live recorder would have written for these transactions. */
        fun replayed(tx: TripRows<TransactionRecord>): TripRows<SynchronizedSample> {
            fun replay(rows: Sequence<TransactionRecord>): Sequence<SynchronizedSample> {
                var acc = SynchronizedSample(timestampUtc = "", timestampMonotonic = 0L)
                return rows.map { row -> RecordingManager.mergeSample(acc, row).copy(altitudeM = row.altitudeM).also { acc = it } }
            }
            return if (tx.list != null) of(replay(tx.list.asSequence()).toList())
            else TripRows(null, tx.file) { replay(tx.parse(it)) }
        }
    }
}

/** Everything the trip record needs from the transactions, collected in one pass. */
class TripStats {
    var rows = 0; private set
    var startMs: Long? = null; private set
    var endMs: Long? = null; private set
    var firstStamp: String? = null; private set
    var maxRpm: Double? = null; private set
    var maxSpeed: Double? = null; private set
    var maxCoolant: Double? = null; private set
    private var voltSum = 0.0
    private var voltRows = 0
    val avgVolt: Double? get() = if (voltRows > 0) voltSum / voltRows else null
    var firstLevel: Double? = null; private set
    var lastLevel: Double? = null; private set
    private val ecus = LinkedHashSet<String>()
    val detectedEcus: String get() = ecus.joinToString(", ").ifBlank { "7E8" }

    /** Only what the refuel detector looks at, plus the end of the trip. */
    private val refuel = ArrayList<SinceRefuelStats.Row>()
    private var lastRow: SinceRefuelStats.Row? = null
    val refuelRows: List<SinceRefuelStats.Row> get() = refuel + listOfNotNull(lastRow)

    fun add(tx: TransactionRecord) {
        rows++
        if (firstStamp == null) firstStamp = tx.timestampUtc
        val wall = SessionRecoveryPolicy.wallEpochMs(tx.timestampUtc, tx.timestampMonotonic)
        if (wall in RecordTime.MIN_PLAUSIBLE_EPOCH_MS..RecordTime.MAX_PLAUSIBLE_EPOCH_MS) {
            startMs = minOf(startMs ?: wall, wall)
            endMs = maxOf(endMs ?: wall, wall)
        }
        if (tx.canRxId.isNotBlank()) ecus += tx.canRxId
        val at = RecordTime.instantOf(tx.timestampMonotonic, tx.timestampUtc) ?: tx.timestampMonotonic
        val pid = TripFuelSummary.normalizePidKey(tx.pid)
        val v = tx.decodedValue
        lastRow = SinceRefuelStats.Row(at, "", null)
        if (v == null) return
        when (pid) {
            "010C" -> maxRpm = maxOf(maxRpm ?: v, v)
            "010D" -> maxSpeed = maxOf(maxSpeed ?: v, v)
            "0105" -> maxCoolant = maxOf(maxCoolant ?: v, v)
            "0142" -> { voltSum += v; voltRows++ }
            "012F" -> { if (firstLevel == null) firstLevel = v; lastLevel = v }
        }
        if (pid in REFUEL_PIDS) refuel += SinceRefuelStats.Row(at, pid, v)
    }

    private companion object {
        val REFUEL_PIDS = setOf(
            RefuelEventDetector.PID_LEVEL, RefuelEventDetector.PID_SPEED,
            RefuelEventDetector.PID_ODO, RefuelEventDetector.PID_RPM
        )
    }
}

/** Altitude and voltage range of the wide sample rows, collected in one pass. */
class SampleStats {
    var rows = 0; private set
    private val alt = com.example.analysis.AltitudeStats()
    val altitude: com.example.analysis.AltitudeStats? get() = alt.takeIf { it.sampleCount > 0 }
    var voltage: com.example.analysis.VoltageExtremes? = null; private set
    private var voltSum = 0.0
    private var voltRows = 0
    val avgVolt: Double? get() = if (voltRows > 0) voltSum / voltRows else null
    var startMs: Long? = null; private set
    var endMs: Long? = null; private set
    var firstStamp: String? = null; private set
    var maxRpm: Double? = null; private set
    var maxSpeed: Double? = null; private set
    var maxCoolant: Double? = null; private set

    fun add(s: SynchronizedSample) {
        rows++
        if (firstStamp == null) firstStamp = s.timestampUtc
        val wall = RecordTime.parseMillis(s.timestampUtc) ?: s.timestampMonotonic
        if (wall in RecordTime.MIN_PLAUSIBLE_EPOCH_MS..RecordTime.MAX_PLAUSIBLE_EPOCH_MS) {
            startMs = minOf(startMs ?: wall, wall)
            endMs = maxOf(endMs ?: wall, wall)
        }
        s.altitudeM?.let { alt.record(it) }
        s.rpm?.let { maxRpm = maxOf(maxRpm ?: it, it) }
        s.speedKmh?.let { maxSpeed = maxOf(maxSpeed ?: it, it) }
        s.coolantC?.let { maxCoolant = maxOf(maxCoolant ?: it, it) }
        s.voltageV?.let { v ->
            voltSum += v; voltRows++
            val now = voltage
            val at = s.timestampMonotonic
            if (now == null) voltage = com.example.analysis.VoltageExtremes(v, at, v, at)
            else if (v < now.minV) voltage = now.copy(minV = v, minTs = at)
            else if (v > now.maxV) voltage = now.copy(maxV = v, maxTs = at)
        }
    }
}
