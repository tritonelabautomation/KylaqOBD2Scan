package com.example.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Detailed Refuel Event with Petrol Bunk, Dispenser Nozzle & Auto-Cut Off Tracking.
 */
data class RefuelBunkRecord(
    val idMs: Long = System.currentTimeMillis(),
    val timestampUtc: String = RecordTime.stamp(idMs),
    val stationName: String,
    val nozzleId: String = "Nozzle #1",
    val fuelGrade: String = "X95",
    val autoCutPercent: Double, // PID 012F % at auto-cut off
    val startLevelPercent: Double, // PID 012F % before refuel started
    val pumpLitres: Double, // Ground truth from dispenser / receipt OCR
    val floatDeltaLitres: Double, // Calculated from PID 012F float delta * 50.0L
    val pricePerL: Double = 0.0,
    val totalCost: Double = 0.0,
    val odometerKm: Double? = null,
    val midSinceRefuelKm: Double? = null,
    val midRangeKm: Double? = null,
    val midEconomyKmL: Double? = null,
    val receiptPhotoUri: String? = null,
    val midPhotoUri: String? = null,
    val note: String = "",
    val additiveName: String? = null,
    val additiveDosageMl: Double? = null,
    val additiveCost: Double? = null,
    /**
     * Owner ground-truth cutoff classification:
     * - `false` = stopped cleanly at nozzle auto-cutoff
     * - `true`  = operator filled past auto-cutoff (topped off / rounded up into filler neck)
     * - `null`  = unconfirmed
     */
    val overfilledAfterAutoCut: Boolean? = null
) {
    val hasAdditive: Boolean get() = !additiveName.isNullOrBlank() && !additiveName.equals("None", ignoreCase = true)

    /**
     * True only when both pre-refuel and post-refuel PID 012F levels represent an actual OBD float
     * sweep rather than a manual receipt saved with blank tank-level fields (which historically
     * defaulted to `startLevelPercent = 0.0` and `autoCutPercent = 100.0`, turning a 37.5 L receipt
     * into a bogus `37.5 L` tank capacity).
     */
    val hasMeasuredObdSweep: Boolean
        get() {
            val deltaPct = autoCutPercent - startLevelPercent
            if (deltaPct <= 5.0) return false
            if (startLevelPercent <= 0.05 && autoCutPercent >= 99.9) return false
            return true
        }

    /** Float Sensor Error vs Ground Truth Pump Liters */
    val floatErrorPct: Double
        get() = if (hasMeasuredObdSweep && pumpLitres > 0.05) ((pumpLitres - floatDeltaLitres) / pumpLitres) * 100.0 else 0.0

    /** Effective Calibrated Tank Capacity derived from this refuel fill */
    val calibratedTankCapacityL: Double
        get() {
            val deltaPct = autoCutPercent - startLevelPercent
            return if (hasMeasuredObdSweep && pumpLitres > 0.5) (pumpLitres / (deltaPct / 100.0)) else 50.0
        }
}

data class BunkNozzleStat(
    val stationName: String,
    val nozzleId: String,
    val fillCount: Int,
    val avgAutoCutPercent: Double,
    val minAutoCutPercent: Double,
    val maxAutoCutPercent: Double,
    val avgFloatErrorPct: Double,
    val avgCalibratedTankL: Double,
    val lastFillDate: String,
    val overfillCount: Int = 0
)

/**
 * Persistence store & Analytics engine for Petrol Bunks & Dispenser Nozzles.
 */
object BunkNozzleStore {

    private const val PREFS_NAME = "bunk_nozzle_store"
    private const val KEY_RECORDS = "refuel_bunk_records"

    fun save(context: Context, record: RefuelBunkRecord) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = getAll(context).filterNot { it.idMs == record.idMs }.toMutableList()
        current.add(0, record)
        val jsonArray = JSONArray()
        current.take(300).forEach { jsonArray.put(encodeToJson(it)) }
        prefs.edit().putString(KEY_RECORDS, jsonArray.toString()).apply()
    }

    fun getAll(context: Context): List<RefuelBunkRecord> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RECORDS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val list = mutableListOf<RefuelBunkRecord>()
            for (i in 0 until array.length()) {
                decodeFromJson(array.getJSONObject(i))?.let { list.add(it) }
            }
            list.sortedByDescending { it.idMs }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun load(context: Context): List<RefuelBunkRecord> = getAll(context)

    /**
     * Median calibrated tank capacity (litres) across valid clean auto-cutoff fills (`>= 10%` measured
     * OBD level rise, `> 2 L` pumped, implied capacity in `45..58 L` for Kylaq's 50 L nominal tank).
     * Excludes manual receipts without OBD level sweeps (`0 -> 100%` placeholders), fills marked
     * `overfilledAfterAutoCut == true`, and unconfirmed suspected overfills.
     */
    fun calibratedTankCapacityOrNull(records: List<RefuelBunkRecord>): Double? {
        val valid = records.asSequence()
            .filter { it.hasMeasuredObdSweep && (it.autoCutPercent - it.startLevelPercent) >= 10.0 && it.pumpLitres > 2.0 }
            .filter { it.overfilledAfterAutoCut != true }
            .filter { it.overfilledAfterAutoCut == false || !com.example.analysis.AutoCutOverfillAuditor.isRecordSuspectedOverfill(it, records) }
            .mapNotNull { rec ->
                val cap = rec.calibratedTankCapacityL
                val maxAllowed = if (rec.overfilledAfterAutoCut == false) 58.0 else 54.5
                val minAllowed = if (rec.overfilledAfterAutoCut == false) 45.0 else 46.0
                cap.takeIf { it in minAllowed..maxAllowed }
            }
            .sorted()
            .toList()
        if (valid.isEmpty()) return null
        val mid = valid.size / 2
        return if (valid.size % 2 == 1) valid[mid] else (valid[mid - 1] + valid[mid]) / 2.0
    }

    fun calibratedTankCapacityOrNull(context: Context): Double? =
        calibratedTankCapacityOrNull(getAll(context))

    /**
     * Resolves the active calibrated tank capacity: prefers an explicit calibration stored in
     * [SettingsRepository.tankCapacityL], falling back to [BunkNozzleStore] refuel calibrations when
     * settings still sit at the nominal 50.0 L spec, and finally to [settingsCapacityL].
     */
    fun resolveTankCapacityL(context: Context, settingsCapacityL: Double): Double {
        val safeSettings = if (settingsCapacityL in 45.0..58.0) {
            settingsCapacityL
        } else {
            com.example.engine.PowertrainModel.TANK_CAPACITY_L
        }
        return calibratedTankCapacityOrNull(context) ?: safeSettings
    }

    fun delete(context: Context, idMs: Long) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val updated = getAll(context).filterNot { it.idMs == idMs }
        val jsonArray = JSONArray()
        updated.forEach { jsonArray.put(encodeToJson(it)) }
        prefs.edit().putString(KEY_RECORDS, jsonArray.toString()).apply()
    }

    /**
     * Updates [RefuelBunkRecord.overfilledAfterAutoCut] on a record matched by exact [idMs]
     * or close odometer/timestamp/litres pairing.
     */
    fun setOverfilledAfterAutoCut(
        context: Context,
        idMs: Long,
        odometerKm: Double? = null,
        pumpLitres: Double? = null,
        overfilled: Boolean?
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = getAll(context)
        val targetId = current.firstOrNull { it.idMs == idMs }?.idMs
            ?: current.firstOrNull { rec ->
                val sameLitres = pumpLitres != null && kotlin.math.abs(rec.pumpLitres - pumpLitres) <= 0.6
                val closeOdo = odometerKm != null && rec.odometerKm != null && kotlin.math.abs(rec.odometerKm - odometerKm) <= 15.0
                val closeTime = kotlin.math.abs(rec.idMs - idMs) <= 24L * 3600L * 1000L
                sameLitres && (closeOdo || closeTime)
            }?.idMs
            ?: return false

        val updated = current.map { if (it.idMs == targetId) it.copy(overfilledAfterAutoCut = overfilled) else it }
        val jsonArray = JSONArray()
        updated.forEach { jsonArray.put(encodeToJson(it)) }
        prefs.edit().putString(KEY_RECORDS, jsonArray.toString()).apply()
        return true
    }

    /**
     * Aggregates stats per Bunk & Nozzle to evaluate auto-cut off variations.
     * Excludes confirmed operator overfills (`overfilledAfterAutoCut == true`) from cutoff % and
     * tank-size averages whenever at least one non-overfilled fill exists for that nozzle.
     */
    fun statsPerBunkAndNozzle(context: Context): List<BunkNozzleStat> {
        val records = getAll(context)
        if (records.isEmpty()) return emptyList()

        return records.groupBy { "${it.stationName.trim()} | ${it.nozzleId.trim()}" }
            .map { (_, group) ->
                val first = group.first()
                val overfillCount = group.count { it.overfilledAfterAutoCut == true }
                val cleanGroup = group.filter {
                    it.overfilledAfterAutoCut != true &&
                        (it.overfilledAfterAutoCut == false || !com.example.analysis.AutoCutOverfillAuditor.isRecordSuspectedOverfill(it, records))
                }.ifEmpty {
                    group.filter { it.overfilledAfterAutoCut != true }.ifEmpty { group }
                }

                val cuts = cleanGroup.map { it.autoCutPercent }
                val errors = cleanGroup.map { it.floatErrorPct }
                val caps = cleanGroup.map { it.calibratedTankCapacityL }

                BunkNozzleStat(
                    stationName = first.stationName,
                    nozzleId = first.nozzleId,
                    fillCount = group.size,
                    avgAutoCutPercent = cuts.average(),
                    minAutoCutPercent = cuts.minOrNull() ?: first.autoCutPercent,
                    maxAutoCutPercent = cuts.maxOrNull() ?: first.autoCutPercent,
                    avgFloatErrorPct = errors.average(),
                    avgCalibratedTankL = caps.average(),
                    lastFillDate = first.timestampUtc.take(10),
                    overfillCount = overfillCount
                )
            }.sortedByDescending { it.fillCount }
    }

    private fun encodeToJson(r: RefuelBunkRecord): JSONObject {
        val json = JSONObject()
        json.put("idMs", r.idMs)
        json.put("timestampUtc", r.timestampUtc)
        json.put("stationName", r.stationName)
        json.put("nozzleId", r.nozzleId)
        json.put("fuelGrade", r.fuelGrade)
        json.put("autoCutPercent", r.autoCutPercent)
        json.put("startLevelPercent", r.startLevelPercent)
        json.put("pumpLitres", r.pumpLitres)
        json.put("floatDeltaLitres", r.floatDeltaLitres)
        json.put("pricePerL", r.pricePerL)
        json.put("totalCost", r.totalCost)
        r.odometerKm?.let { json.put("odometerKm", it) }
        r.midSinceRefuelKm?.let { json.put("midSinceRefuelKm", it) }
        r.midRangeKm?.let { json.put("midRangeKm", it) }
        r.midEconomyKmL?.let { json.put("midEconomyKmL", it) }
        r.receiptPhotoUri?.let { json.put("receiptPhotoUri", it) }
        r.midPhotoUri?.let { json.put("midPhotoUri", it) }
        r.additiveName?.let { json.put("additiveName", it) }
        r.additiveDosageMl?.let { json.put("additiveDosageMl", it) }
        r.additiveCost?.let { json.put("additiveCost", it) }
        r.overfilledAfterAutoCut?.let { json.put("overfilledAfterAutoCut", it) }
        json.put("note", r.note)
        return json
    }

    private fun decodeFromJson(json: JSONObject): RefuelBunkRecord? {
        return try {
            val overfilled = if (json.has("overfilledAfterAutoCut") && !json.isNull("overfilledAfterAutoCut")) {
                json.optBoolean("overfilledAfterAutoCut")
            } else null
            RefuelBunkRecord(
                idMs = json.optLong("idMs", System.currentTimeMillis()),
                timestampUtc = json.optString("timestampUtc", ""),
                stationName = json.optString("stationName", "Petrol Pump"),
                nozzleId = json.optString("nozzleId", "Nozzle #1"),
                fuelGrade = json.optString("fuelGrade", "X95"),
                autoCutPercent = json.optDouble("autoCutPercent", 100.0),
                startLevelPercent = json.optDouble("startLevelPercent", 0.0),
                pumpLitres = json.optDouble("pumpLitres", 0.0),
                floatDeltaLitres = json.optDouble("floatDeltaLitres", 0.0),
                pricePerL = json.optDouble("pricePerL", 0.0),
                totalCost = json.optDouble("totalCost", 0.0),
                odometerKm = json.optDouble("odometerKm", Double.NaN).takeIf { !it.isNaN() },
                midSinceRefuelKm = json.optDouble("midSinceRefuelKm", Double.NaN).takeIf { !it.isNaN() },
                midRangeKm = json.optDouble("midRangeKm", Double.NaN).takeIf { !it.isNaN() },
                midEconomyKmL = json.optDouble("midEconomyKmL", Double.NaN).takeIf { !it.isNaN() },
                receiptPhotoUri = json.optString("receiptPhotoUri", null)?.takeIf { it.isNotBlank() && it != "null" },
                midPhotoUri = json.optString("midPhotoUri", null)?.takeIf { it.isNotBlank() && it != "null" },
                note = json.optString("note", ""),
                additiveName = json.optString("additiveName", null)?.takeIf { it.isNotBlank() && it != "null" },
                additiveDosageMl = json.optDouble("additiveDosageMl", Double.NaN).takeIf { !it.isNaN() },
                additiveCost = json.optDouble("additiveCost", Double.NaN).takeIf { !it.isNaN() },
                overfilledAfterAutoCut = overfilled
            )
        } catch (e: Exception) {
            null
        }
    }
}
