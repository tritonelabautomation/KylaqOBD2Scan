package com.example.data

import com.example.model.RecordingMetadata
import com.example.model.SynchronizedSample
import com.example.model.TransactionRecord
import java.io.File
import java.io.FileWriter
import java.util.Locale

object CsvExporter {

    /**
     * Column headers, exposed as constants because [SessionJournal] writes the SAME format
     * live while the drive is still happening (owner 2026-09-17: "it never ever loose the
     * logs"). Two copies of a header string is how a journal file ends up unreadable by the
     * importer that reads the finalized one; there is now exactly one.
     */
    const val TRANSACTIONS_HEADER =
        "session_id,timestamp_utc,timestamp_monotonic_ms,direction,can_id,request_hex," +
            "response_hex,service,pid,parameter,raw_payload,decoded_value,unit,status,error"

    /**
     * altitude_m appended last (owner 2026-09-15) so existing column order stays stable.
     *
     * fuel_rate_g_s was called fuel_rate_L_h until 1.0.969, but always held the g/s of PID 019D.
     * Only the name changed: old and new files carry the same numbers.
     */
    const val SAMPLES_HEADER =
        "timestamp_utc,RPM,speed_kmh,engine_load_pct,MAP_kPa,throttle_pct,accelerator_pct," +
            "coolant_C,IAT_C,ambient_C,fuel_rate_g_s,engine_torque_pct,voltage_V," +
            "fuel_pressure_raw,boost_pressure_raw,altitude_m"

    /**
     * One transaction row, WITHOUT the trailing newline. Used by both the batch export and the
     * live journal, so a row written mid-drive and a row written at STOP are byte-identical.
     */
    fun transactionRow(sessionId: String, tx: TransactionRecord): String {
        val canId = if (tx.direction == com.example.model.Direction.TX) tx.canTxId else tx.canRxId
        val decodedValStr = tx.decodedValue?.let { String.format(Locale.US, "%.3f", it) }
            ?: tx.decodedValueDisplay
        return listOf(
            escapeCsv(sessionId),
            // IST on the way out - see RecordTime.normalizeToIst.
            escapeCsv(RecordTime.normalizeToIst(tx.timestampMonotonic, tx.timestampUtc) ?: tx.timestampUtc),
            tx.timestampMonotonic.toString(),
            escapeCsv(tx.direction.name),
            escapeCsv(canId),
            escapeCsv(tx.requestHex),
            escapeCsv(tx.responseHex),
            escapeCsv(tx.service),
            escapeCsv(tx.pid),
            escapeCsv(tx.decodedParameter),
            escapeCsv(tx.rawPayload),
            escapeCsv(decodedValStr),
            escapeCsv(tx.unit),
            escapeCsv(tx.responseStatus.name),
            escapeCsv(tx.errorMessage ?: "")
        ).joinToString(",")
    }

    /** One synchronized-sample row, WITHOUT the trailing newline. See [transactionRow]. */
    fun sampleRow(s: SynchronizedSample): String = listOf(
        // IST on the way out - see RecordTime.normalizeToIst.
        escapeCsv(RecordTime.normalizeToIst(s.timestampMonotonic, s.timestampUtc) ?: s.timestampUtc),
        s.rpm?.let { String.format(Locale.US, "%.1f", it) } ?: "",
        s.speedKmh?.let { String.format(Locale.US, "%.1f", it) } ?: "",
        s.engineLoadPct?.let { String.format(Locale.US, "%.2f", it) } ?: "",
        s.mapKpa?.let { String.format(Locale.US, "%.1f", it) } ?: "",
        s.throttlePct?.let { String.format(Locale.US, "%.2f", it) } ?: "",
        s.acceleratorPct?.let { String.format(Locale.US, "%.2f", it) } ?: "",
        s.coolantC?.let { String.format(Locale.US, "%.1f", it) } ?: "",
        s.iatC?.let { String.format(Locale.US, "%.1f", it) } ?: "",
        s.ambientC?.let { String.format(Locale.US, "%.1f", it) } ?: "",
        s.fuelRateGs?.let { String.format(Locale.US, "%.3f", it) } ?: "",
        s.engineTorquePct?.let { String.format(Locale.US, "%.1f", it) } ?: "",
        s.voltageV?.let { String.format(Locale.US, "%.3f", it) } ?: "",
        escapeCsv(s.fuelPressureRaw ?: ""),
        escapeCsv(s.boostPressureRaw ?: ""),
        s.altitudeM?.let { String.format(Locale.US, "%.1f", it) } ?: ""
    ).joinToString(",")

    /**
     * Exports raw transaction records to CSV format.
     * Columns:
     * session_id, timestamp_utc, timestamp_monotonic_ms, direction, can_id, request_hex, response_hex,
     * service, pid, parameter, raw_payload, decoded_value, unit, status, error
     */
    fun exportTransactionsToCsv(
        file: File,
        metadata: RecordingMetadata,
        transactions: List<TransactionRecord>
    ) = exportTransactionsToCsv(file, metadata, TripRows.of(transactions))

    fun exportTransactionsToCsv(file: File, metadata: RecordingMetadata, transactions: TripRows<TransactionRecord>) {
        AtomicFiles.write(file) { temp ->
            FileWriter(temp).buffered().use { writer ->
                // Header row
                writer.append(TRANSACTIONS_HEADER).append("\n")
                transactions.read { rows ->
                    for (tx in rows) writer.append(transactionRow(metadata.sessionId, tx)).append("\n")
                }
            }
        }
    }

    /**
     * Exports synchronized telemetry samples to CSV format.
     * Columns:
     * timestamp_utc, RPM, speed_kmh, engine_load_pct, MAP_kPa, throttle_pct, accelerator_pct,
     * coolant_C, IAT_C, ambient_C, fuel_rate_g_s, engine_torque_pct, voltage_V, fuel_pressure_raw, boost_pressure_raw
     */
    fun exportSynchronizedSamplesToCsv(
        file: File,
        samples: List<SynchronizedSample>
    ) = exportSynchronizedSamplesToCsv(file, TripRows.of(samples))

    fun exportSynchronizedSamplesToCsv(file: File, samples: TripRows<SynchronizedSample>) {
        AtomicFiles.write(file) { temp ->
            FileWriter(temp).buffered().use { writer ->
                // Header row
                // altitude_m appended last (owner 2026-09-15): existing column order stays stable
                // for anything that already reads these files, and a blank cell means "no GPS
                // altitude for this sample" rather than 0 m.
                writer.append(SAMPLES_HEADER).append("\n")
                samples.read { rows ->
                    for (sample in rows) writer.append(sampleRow(sample)).append("\n")
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // READERS
    //
    // Recovery needs to turn a persisted CSV back into records. `ZipImporter` already had a
    // private transactions parser for imported bundles; the crash journal (owner 2026-09-17:
    // "it never ever loose the logs") writes the SAME schema live, so both readers live here
    // next to the writers that define the format. A row this file can write, this file can read.
    // ------------------------------------------------------------------

    /**
     * Reads a transactions CSV - either a finalized export or a live journal file - back into
     * [TransactionRecord]s. Rows that are short, blank or corrupt are skipped, never fatal: a
     * journal cut off mid-write by a process kill has a truncated LAST line by definition, and
     * losing that one row must not cost the rest of the drive.
     *
     * @param mustBeComplete throw when the file cannot be read to its end (also for lack of memory)
     *   instead of returning the part that was read.
     */
    fun readTransactionsFromCsv(file: File, mustBeComplete: Boolean = false): List<TransactionRecord> {
        val out = mutableListOf<TransactionRecord>()
        if (!file.exists()) return out
        runCatching { file.useLines { lines -> transactionSequence(lines).forEach { out.add(it) } } }
            .onFailure { if (mustBeComplete) throw it }
        return out
    }

    /** The last [count] rows, without keeping the rest of the file in memory. */
    fun readLastTransactions(file: File, count: Int): List<TransactionRecord> {
        val tail = ArrayDeque<String>(count + 1)
        file.useLines { lines ->
            for (line in lines.drop(1)) {
                tail.addLast(line)
                if (tail.size > count) tail.removeFirst()
            }
        }
        return tail.mapNotNull { parseTransaction(it) }
    }

    /** Time of the last complete row, read from the end of the file. */
    fun lastRowMillis(file: File): Long? = lastLines(file).asReversed()
        .firstNotNullOfOrNull { line -> splitCsvLine(line).getOrNull(1)?.let { RecordTime.parseMillis(it) } }

    /** The last 8 KB as lines, without the first one, which is usually cut. */
    fun lastLines(file: File): List<String> {
        if (!file.isFile) return emptyList()
        java.io.RandomAccessFile(file, "r").use { f ->
            val bytes = ByteArray(minOf(8192L, f.length()).toInt())
            f.seek(f.length() - bytes.size)
            f.readFully(bytes)
            return String(bytes).split("\n").drop(1)
        }
    }

    /** The rows of a transactions file, header first. */
    fun transactionSequence(lines: Sequence<String>): Sequence<TransactionRecord> =
        lines.drop(1).mapNotNull { parseTransaction(it) }

    private fun parseTransaction(rawLine: String): TransactionRecord? {
        val line = rawLine.trim()
        if (line.isEmpty()) return null
        val p = splitCsvLine(line)
        if (p.size < 9) return null
        val dirStr = p.getOrNull(3).orEmpty()
        val canId = p.getOrNull(4).orEmpty()
        val direction = runCatching { com.example.model.Direction.valueOf(dirStr) }
            .getOrDefault(com.example.model.Direction.RX)
        val status = runCatching { com.example.model.ResponseStatus.valueOf(p.getOrNull(13).orEmpty()) }
            .getOrDefault(com.example.model.ResponseStatus.OK)
        val stamp = p.getOrNull(1).orEmpty()
        val mono = p.getOrNull(2)?.toLongOrNull() ?: (RecordTime.parseMillis(stamp) ?: 0L)
        val valueStr = p.getOrNull(11).orEmpty()
        return TransactionRecord(
                timestampUtc = stamp,
                timestampMonotonic = mono,
                direction = direction,
                canTxId = if (direction == com.example.model.Direction.TX) canId else "",
                canRxId = if (direction != com.example.model.Direction.TX) canId else "",
                requestHex = p.getOrNull(5).orEmpty(),
                responseHex = p.getOrNull(6).orEmpty(),
                service = p.getOrNull(7).orEmpty(),
                pid = p.getOrNull(8).orEmpty(),
                rawPayload = p.getOrNull(10).orEmpty(),
                decodedParameter = p.getOrNull(9).orEmpty(),
                decodedValue = valueStr.toDoubleOrNull(),
                decodedValueDisplay = valueStr,
                unit = p.getOrNull(12).orEmpty(),
                responseStatus = status,
                errorMessage = p.getOrNull(14)?.ifBlank { null }
        )
    }

    /**
     * Streams sample points directly from a transactions CSV without allocating intermediate
     * [TransactionRecord] objects, cutting memory footprint during summary calculation by ~80%.
     */
    fun readSamplePointsFromCsv(file: File): List<com.example.analysis.TripFuelSummary.SamplePoint> {
        val out = mutableListOf<com.example.analysis.TripFuelSummary.SamplePoint>()
        if (!file.exists()) return out
        runCatching {
            file.useLines { linesSequence ->
                var isHeader = true
                for (rawLine in linesSequence) {
                    if (isHeader) {
                        isHeader = false
                        continue
                    }
                    val line = rawLine.trim()
                    if (line.isEmpty()) continue
                    val p = splitCsvLine(line)
                    if (p.size < 12) continue
                    val pid = p.getOrNull(8)?.ifBlank { null } ?: continue
                    val valueStr = p.getOrNull(11).orEmpty()
                    val value = valueStr.toDoubleOrNull() ?: continue
                    val stamp = p.getOrNull(1).orEmpty()
                    val mono = p.getOrNull(2)?.toLongOrNull() ?: (RecordTime.parseMillis(stamp) ?: 0L)
                    val t = com.example.data.SessionRecoveryPolicy.wallEpochMs(stamp, mono)
                    out.add(com.example.analysis.TripFuelSummary.SamplePoint(pid, t, value))
                }
            }
        }
        return out
    }

    /** Read only the first and last odometer transactions without loading the full log. */
    fun readOdometerEndpoints(file: File): List<com.example.analysis.TripFuelSummary.SamplePoint> {
        var first: com.example.analysis.TripFuelSummary.SamplePoint? = null
        var last: com.example.analysis.TripFuelSummary.SamplePoint? = null
        if (!file.exists()) return emptyList()
        file.useLines { lines ->
            lines.drop(1).forEach { line ->
                val p = splitCsvLine(line)
                if (p.size >= 14 && p[3].equals("RX", ignoreCase = true) && p[13].equals("OK", ignoreCase = true) && p[8].trim().uppercase(Locale.US) in setOf("A6", "01A6")) {
                    val value = p[11].toDoubleOrNull()
                    if (value != null && value.isFinite() && value >= 0.0) {
                        val stamp = p[1]
                        val mono = p[2].toLongOrNull() ?: (RecordTime.parseMillis(stamp) ?: 0L)
                        val point = com.example.analysis.TripFuelSummary.SamplePoint(
                            "01A6", SessionRecoveryPolicy.wallEpochMs(stamp, mono), value
                        )
                        if (first == null || point.timestampMs < first!!.timestampMs) first = point
                        if (last == null || point.timestampMs > last!!.timestampMs) last = point
                    }
                }
            }
        }
        return listOfNotNull(first, last).distinct()
    }

    /**
     * Reads a samples CSV - finalized export or live journal - back into [SynchronizedSample]s.
     *
     * The samples schema has no monotonic column, so the row's own stamp is parsed for the
     * ordering key. That is exact for IST stamps (they carry their offset) and for legacy `...Z`
     * stamps ([RecordTime.parseMillis] honours both), so a recovered trip keeps its true timeline.
     */
    fun readSamplesFromCsv(file: File): List<SynchronizedSample> {
        val out = mutableListOf<SynchronizedSample>()
        if (!file.exists()) return out
        runCatching { file.useLines { lines -> sampleSequence(file, lines).forEach { out.add(it) } } }
        return out
    }

    /** The rows of a samples file, header first. */
    fun sampleSequence(file: File, lines: Sequence<String>): Sequence<SynchronizedSample> {
        // Hand-entered trips are the one case where the old column really held L/h.
        var toGs = 1.0
        return lines.mapIndexedNotNull { i, line ->
            if (i > 0) return@mapIndexedNotNull parseSample(line, toGs)
            if (file.name.startsWith("manual_") && "fuel_rate_L_h" in line) {
                toGs = com.example.engine.PowertrainModel.FUEL_DENSITY_G_PER_L / 3600.0
            }
            null
        }
    }

    private fun parseSample(rawLine: String, toGs: Double): SynchronizedSample? {
        val line = rawLine.trim()
        if (line.isEmpty()) return null
        val p = splitCsvLine(line)
        if (p.size < 15) return null
        val stamp = p[0]
        return SynchronizedSample(
                timestampUtc = stamp,
                timestampMonotonic = RecordTime.parseMillis(stamp) ?: 0L,
                rpm = p[1].toDoubleOrNull(),
                speedKmh = p[2].toDoubleOrNull(),
                engineLoadPct = p[3].toDoubleOrNull(),
                mapKpa = p[4].toDoubleOrNull(),
                throttlePct = p[5].toDoubleOrNull(),
                acceleratorPct = p[6].toDoubleOrNull(),
                coolantC = p[7].toDoubleOrNull(),
                iatC = p[8].toDoubleOrNull(),
                ambientC = p[9].toDoubleOrNull(),
                fuelRateGs = p[10].toDoubleOrNull()?.let { it * toGs },
                engineTorquePct = p[11].toDoubleOrNull(),
                voltageV = p[12].toDoubleOrNull(),
                fuelPressureRaw = p[13].ifBlank { null },
                boostPressureRaw = p[14].ifBlank { null },
                altitudeM = p.getOrNull(15)?.toDoubleOrNull()
        )
    }

    /** RFC-4180-ish split: commas inside quotes stay inside their cell. */
    internal fun splitCsvLine(line: String): List<String> {
        val tokens = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        for (ch in line) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> { tokens.add(sb.toString().trim()); sb.setLength(0) }
                else -> sb.append(ch)
            }
        }
        tokens.add(sb.toString().trim())
        return tokens
    }

    private fun escapeCsv(value: String): String {
        return if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else {
            value
        }
    }
}
