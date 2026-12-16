package com.example.data.db

import android.content.Context
import com.example.ai.AiAnalysisEngine
import com.example.ai.CarDoctorReport
import com.example.ai.DoctorObservation
import com.example.ai.RuleBasedAnalysisEngine
import com.example.data.db.entities.*
import com.example.model.TransactionRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class TripRepository(context: Context) {

    private val db = AppDatabase.getInstance(context)
    private val tripDao = db.tripDao()
    private val sampleDao = db.telemetrySampleDao()
    private val rawLogDao = db.rawLogDao()
    private val eventDao = db.diagnosticEventDao()
    private val aiAnalysisDao = db.aiAnalysisDao()
    private val newEntitiesDao = db.newEntitiesDao()

    private val ruleBasedEngine: AiAnalysisEngine = RuleBasedAnalysisEngine()

    val allTripsFlow: Flow<List<TripEntity>> = tripDao.getAllTripsFlow()

    /**
     * Visible trips only — child legs of merged runs (mergedIntoId != null) are hidden
     * so the list shows just the consolidated Merged Run parent.
     */
    val visibleTripsFlow: Flow<List<TripEntity>> = tripDao.getVisibleTripsFlow()

    val allVehiclesFlow: Flow<List<VehicleEntity>> = newEntitiesDao.getAllVehicles()
    val protocolTestResultsFlow: Flow<List<ProtocolTestResultEntity>> = newEntitiesDao.getProtocolTestResults()
    val dtcRecordsFlow: Flow<List<DtcRecordEntity>> = newEntitiesDao.getDtcRecords()

    suspend fun insertVehicle(vehicle: VehicleEntity) = withContext(Dispatchers.IO) {
        newEntitiesDao.insertVehicle(vehicle)
    }

    suspend fun insertProtocolTestResult(result: ProtocolTestResultEntity) = withContext(Dispatchers.IO) {
        newEntitiesDao.insertProtocolTestResult(result)
    }

    suspend fun insertDtcRecord(record: DtcRecordEntity) = withContext(Dispatchers.IO) {
        newEntitiesDao.insertDtcRecord(record)
    }

    suspend fun insertServiceRecord(record: ServiceRecordEntity) = withContext(Dispatchers.IO) {
        newEntitiesDao.insertServiceRecord(record)
    }
    
    fun getServiceRecordsForVehicle(vehicleId: String): Flow<List<ServiceRecordEntity>> = newEntitiesDao.getServiceRecords(vehicleId)

    fun getTripByIdFlow(tripId: String): Flow<TripEntity?> = tripDao.getTripByIdFlow(tripId)

    fun getSamplesForTripFlow(tripId: String): Flow<List<TelemetrySampleEntity>> =
        sampleDao.getSamplesForTripFlow(tripId)

    fun getRawLogsForTripFlow(tripId: String): Flow<List<RawLogEntity>> =
        rawLogDao.getRawLogsForTripFlow(tripId)

    fun getEventsForTripFlow(tripId: String): Flow<List<DiagnosticEventEntity>> =
        eventDao.getEventsForTripFlow(tripId)

    fun getAnalysisForTripFlow(tripId: String): Flow<AiAnalysisEntity?> =
        aiAnalysisDao.getAnalysisForTripFlow(tripId)

    suspend fun getTripById(tripId: String): TripEntity? = withContext(Dispatchers.IO) {
        tripDao.getTripById(tripId)
    }

    suspend fun getSamplesForTrip(tripId: String): List<TelemetrySampleEntity> = withContext(Dispatchers.IO) {
        sampleDao.getSamplesForTrip(tripId)
    }

    suspend fun getRawLogsForTrip(tripId: String): List<RawLogEntity> = withContext(Dispatchers.IO) {
        rawLogDao.getRawLogsForTrip(tripId)
    }

    suspend fun getEventsForTrip(tripId: String): List<DiagnosticEventEntity> = withContext(Dispatchers.IO) {
        eventDao.getEventsForTrip(tripId)
    }

    suspend fun getAnalysisForTrip(tripId: String): AiAnalysisEntity? = withContext(Dispatchers.IO) {
        aiAnalysisDao.getAnalysisForTrip(tripId)
    }

    suspend fun getVisibleTrips(): List<TripEntity> = withContext(Dispatchers.IO) {
        tripDao.getVisibleTrips()
    }

    suspend fun getChildLegs(parentTripId: String): List<TripEntity> = withContext(Dispatchers.IO) {
        tripDao.getChildLegs(parentTripId)
    }

    suspend fun getChildLegCount(parentTripId: String): Int = withContext(Dispatchers.IO) {
        tripDao.getChildLegCount(parentTripId)
    }

    /**
     * Hide [childTripId] behind the consolidated Merged Run parent [parentTripId].
     * The child row is kept (samples/logs intact) but excluded from visible lists.
     */
    suspend fun markTripMerged(childTripId: String, parentTripId: String) = withContext(Dispatchers.IO) {
        tripDao.markMerged(childTripId, parentTripId)
    }

    /** Vehicle odometer (km) for ODO start/end snapshots; null when unknown. */
    suspend fun getVehicleOdometerKm(vehicleId: String): Double? = withContext(Dispatchers.IO) {
        newEntitiesDao.getVehicleById(vehicleId)?.odometerKm?.toDouble()
    }

    suspend fun insertTrip(trip: TripEntity) = withContext(Dispatchers.IO) {
        tripDao.insertTrip(trip)
    }

    suspend fun updateTrip(trip: TripEntity) = withContext(Dispatchers.IO) {
        tripDao.updateTrip(trip)
    }

    suspend fun insertSamples(samples: List<TelemetrySampleEntity>) = withContext(Dispatchers.IO) {
        if (samples.isNotEmpty()) {
            sampleDao.insertSamples(samples)
        }
    }

    suspend fun insertRawLogs(logs: List<RawLogEntity>) = withContext(Dispatchers.IO) {
        if (logs.isNotEmpty()) {
            rawLogDao.insertRawLogs(logs)
        }
    }

    suspend fun insertDiagnosticEvent(event: DiagnosticEventEntity) = withContext(Dispatchers.IO) {
        eventDao.insertEvent(event)
    }

    suspend fun runAiCarDoctorAnalysis(tripId: String): CarDoctorReport = withContext(Dispatchers.IO) {
        val trip = tripDao.getTripById(tripId) ?: throw IllegalArgumentException("Trip $tripId not found")
        val samples = sampleDao.getSamplesForTrip(tripId)
        val events = eventDao.getEventsForTrip(tripId)

        val report = ruleBasedEngine.analyzeTrip(trip, samples, events)

        // Store analysis in Room database
        val nowUtc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(Date())
        val obsArray = JSONArray()
        report.observations.forEach { obs ->
            val obj = JSONObject().apply {
                put("category", obs.category)
                put("severity", obs.severity)
                put("title", obs.title)
                put("desc", obs.description)
                put("cause", obs.possibleCause)
                put("rec", obs.recommendation)
            }
            obsArray.put(obj)
        }

        val recArray = JSONArray()
        report.recommendedChecks.forEach { recArray.put(it) }

        val entity = AiAnalysisEntity(
            tripId = tripId,
            timestamp = System.currentTimeMillis(),
            timestampUtc = nowUtc,
            provider = report.provider,
            model = report.model,
            overallHealth = report.overallHealth,
            healthScore = report.healthScore,
            drivingSummary = report.drivingSummary,
            engineBehavior = report.engineBehavior,
            temperatureBehavior = report.temperatureBehavior,
            voltageBehavior = report.voltageBehavior,
            throttleLoadBehavior = report.throttleLoadBehavior,
            potentialAnomalies = obsArray.toString(),
            recommendedChecks = recArray.toString(),
            confidence = report.confidence,
            privacyMode = "LOCAL_ONLY"
        )
        aiAnalysisDao.insertAnalysis(entity)

        // Update trip health score
        tripDao.updateTrip(trip.copy(healthScore = report.healthScore))

        report
    }

    suspend fun deleteTrip(tripId: String) = withContext(Dispatchers.IO) {
        tripDao.deleteTripById(tripId)
        sampleDao.deleteSamplesForTrip(tripId)
        rawLogDao.deleteRawLogsForTrip(tripId)
        eventDao.deleteEventsForTrip(tripId)
        aiAnalysisDao.deleteAnalysisForTrip(tripId)
    }

    suspend fun deleteAllTrips() = withContext(Dispatchers.IO) {
        tripDao.deleteAllTrips()
        sampleDao.deleteAllSamples()
        rawLogDao.deleteAllRawLogs()
        eventDao.deleteAllEvents()
        aiAnalysisDao.deleteAllAnalyses()
    }

    suspend fun getStorageStats(): StorageStats = withContext(Dispatchers.IO) {
        val tripCount = tripDao.getTripCount()
        val sampleCount = sampleDao.getTotalSampleCount()
        val rawLogCount = rawLogDao.getTotalRawLogCount()
        StorageStats(
            tripCount = tripCount,
            sampleCount = sampleCount,
            rawLogCount = rawLogCount
        )
    }
}

data class StorageStats(
    val tripCount: Int,
    val sampleCount: Int,
    val rawLogCount: Int
)

// ---------------------------------------------------------------------------
// Pure helpers (no Android dependencies — unit-testable on the JVM)
// ---------------------------------------------------------------------------

/** In-memory visible-trip filter: hides child legs of merged runs. */
fun visibleTrips(trips: List<TripEntity>): List<TripEntity> =
    trips.filter { it.mergedIntoId == null }

/** Number of child legs consolidated into [parentTripId]. */
fun childLegCount(trips: List<TripEntity>, parentTripId: String): Int =
    trips.count { it.mergedIntoId == parentTripId }

/**
 * Trapezoidal distance (km) from speed samples.
 * @param speedSamples (timestampMs, speedKmh) pairs; sorted internally.
 */
fun integrateDistanceKm(speedSamples: List<Pair<Long, Double>>): Double {
    if (speedSamples.size < 2) return 0.0
    val sorted = speedSamples.sortedBy { it.first }
    var distanceKm = 0.0
    for (i in 1 until sorted.size) {
        val dtMs = sorted[i].first - sorted[i - 1].first
        if (dtMs <= 0L) continue
        val avgSpeedKmh = (sorted[i - 1].second + sorted[i].second) / 2.0
        distanceKm += avgSpeedKmh * (dtMs / 3_600_000.0)
    }
    return distanceKm
}

/** ODO line for a trip card, e.g. "ODO: Start 12,345.6 km → End 12,367.8 km (Δ +22.2 km)". */
fun formatOdoLine(trip: TripEntity): String =
    formatOdoLine(trip.startOdometerKm, trip.endOdometerKm, trip.distanceKm)

/**
 * ODO line from raw values. Falls back gracefully when the vehicle odometer is
 * unknown: "ODO: Start — → End — (Δ +22.2 km)", or "ODO: not recorded" when
 * neither odometer nor distance data exists.
 */
fun formatOdoLine(startKm: Double?, endKm: Double?, distanceKm: Double): String {
    val deltaKm = when {
        startKm != null && endKm != null -> endKm - startKm
        distanceKm > 0.0 -> distanceKm
        else -> return "ODO: not recorded"
    }
    val startStr = if (startKm != null) formatKm(startKm) else "—"
    val endStr = if (endKm != null) formatKm(endKm) else "—"
    val deltaStr = if (deltaKm >= 0.0) "+${formatKm(deltaKm)}" else formatKm(deltaKm)
    return "ODO: Start $startStr km → End $endStr km (Δ $deltaStr km)"
}

private fun formatKm(value: Double): String =
    String.format(Locale.US, "%,.1f", value)
