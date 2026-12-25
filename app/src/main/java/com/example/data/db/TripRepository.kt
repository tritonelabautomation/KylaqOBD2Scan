package com.example.data.db

import android.content.Context
import com.example.ai.AiAnalysisEngine
import com.example.ai.CarDoctorReport
import com.example.ai.DoctorObservation
import com.example.ai.RuleBasedAnalysisEngine
import com.example.data.db.dao.SampleRow
import com.example.data.db.entities.*
import com.example.model.TransactionRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import androidx.room.withTransaction
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class TripRepository(context: Context) {
    private companion object {
        /** About three hours of driving. Longer trips are loaded without the texts of every row. */
        const val FULL_ROWS = 120_000
    }


    private val db = AppDatabase.getInstance(context)
    private val tripDao = db.tripDao()
    private val sampleDao = db.telemetrySampleDao()
    private val rawLogDao = db.rawLogDao()
    private val eventDao = db.diagnosticEventDao()
    private val aiAnalysisDao = db.aiAnalysisDao()
    private val newEntitiesDao = db.newEntitiesDao()

    private val ruleBasedEngine: AiAnalysisEngine = RuleBasedAnalysisEngine()

    val allTripsIncludingChildrenFlow: Flow<List<TripEntity>> = tripDao.getAllTripsFlow()
    val allTripsFlow: Flow<List<TripEntity>> = allTripsIncludingChildrenFlow.map { trips -> trips.filter { it.mergedIntoId == null } }
    fun childrenFlow(parentId: String): Flow<List<TripEntity>> = tripDao.getChildrenFlow(parentId)

    suspend fun linkMergedChildren(parentId: String, childIds: List<String>) = db.withTransaction {
        val parent = tripDao.getTripById(parentId)
        check(parent != null && parent.mergedIntoId == null) { "Merged trip is unavailable" }
        check(parentId !in childIds && childIds.distinct().size == childIds.size) { "Invalid child trips" }
        check(tripDao.linkChildren(childIds, parentId) == childIds.size) { "Some selected trips are unavailable or already merged" }
    }
    suspend fun archivePossibleMergedLeg(parentId: String, childId: String) = db.withTransaction {
        val parent = tripDao.getTripById(parentId)
        check(parent != null && parent.mergedIntoId == null && parent.title.startsWith("Merged Run", ignoreCase = true)) { "Merged trip is unavailable" }
        check(parentId != childId) { "A trip cannot contain itself" }
        check(tripDao.linkChildren(listOf(childId), parentId) == 1) { "Leg is unavailable or already archived" }
    }
    /** Hides the trip for [com.example.data.DeletedTrips.KEEP_DAYS] days. False = this trip can't be kept that way. */
    suspend fun markDeleted(tripId: String, nowMs: Long): Boolean = withContext(Dispatchers.IO) {
        tripDao.markDeleted(tripId, com.example.data.DeletedTrips.mark(nowMs)) == 1
    }
    suspend fun restoreDeleted(tripId: String): Boolean = withContext(Dispatchers.IO) { tripDao.restoreDeleted(tripId) == 1 }
    suspend fun expiredTripIds(nowMs: Long): List<String> = withContext(Dispatchers.IO) {
        tripDao.getAllTripsIncludingChildren().filter { com.example.data.DeletedTrips.expired(it.mergedIntoId, nowMs) }.map { it.id }
    }
    suspend fun restoreArchivedLeg(parentId: String, childId: String) = db.withTransaction {
        check(tripDao.releaseChild(parentId, childId) == 1) { "Archived leg is no longer linked to that trip" }
    }
    val allVehiclesFlow: Flow<List<VehicleEntity>> = newEntitiesDao.getAllVehicles()
    val protocolTestResultsFlow: Flow<List<ProtocolTestResultEntity>> = newEntitiesDao.getProtocolTestResults()
    val dtcRecordsFlow: Flow<List<DtcRecordEntity>> = newEntitiesDao.getDtcRecords()

    suspend fun insertVehicle(vehicle: VehicleEntity) = withContext(Dispatchers.IO) {
        newEntitiesDao.insertVehicle(vehicle)
    }

    suspend fun deleteVehicle(vehicleId: String) = withContext(Dispatchers.IO) {
        newEntitiesDao.deleteVehicleById(vehicleId)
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

    suspend fun hiddenTripIds(): Set<String> = withContext(Dispatchers.IO) {
        tripDao.getAllTripsIncludingChildren().filter { it.mergedIntoId != null }.map { it.id }.toSet()
    }

    suspend fun getAllTrips(): List<TripEntity> = withContext(Dispatchers.IO) {
        tripDao.getAllTrips()
    }

    suspend fun recentTrips(limit: Int): List<TripEntity> = withContext(Dispatchers.IO) {
        tripDao.getAllTrips().take(limit)
    }

    suspend fun odometerEndpoints(tripId: String): List<SampleRow> = withContext(Dispatchers.IO) {
        val first = sampleDao.firstOdometerForTrip(tripId)
        val last = sampleDao.lastOdometerForTrip(tripId)
        listOfNotNull(first, last).distinct()
    }

    suspend fun samplesForTrips(tripIds: List<String>, pids: List<String>): List<TelemetrySampleEntity> = withContext(Dispatchers.IO) {
        if (tripIds.isEmpty()) emptyList() else {
            val expanded = pids.flatMap { p ->
                listOf(p, if (p.startsWith("01")) p.substring(2) else "01$p")
            }.distinct()
            sampleDao.getSamplesForTrips(tripIds, expanded)
        }
    }

    suspend fun trendSamples(tripIds: List<String>): List<TelemetrySampleEntity> = withContext(Dispatchers.IO) {
        if (tripIds.isEmpty()) {
            emptyList()
        } else {
            sampleDao.getSamplesForTrips(
                tripIds,
                // Both stored pid forms (4-hex + 2-hex) - see TripTrendAnalyzer.TREND_PROJECTION_PIDS.
                com.example.analysis.TripTrendAnalyzer.TREND_PROJECTION_PIDS
            )
        }
    }

    suspend fun getSamplesForTrip(tripId: String): List<TelemetrySampleEntity> = withContext(Dispatchers.IO) {
        if (sampleDao.countSamplesForTrip(tripId) > FULL_ROWS) sampleDao.getValuesForTrip(tripId)
        else sampleDao.getSamplesForTrip(tripId)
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

    suspend fun insertTrip(trip: TripEntity) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val existing = tripDao.getTripById(trip.id)
            tripDao.insertTrip(trip.copy(mergedIntoId = existing?.mergedIntoId ?: trip.mergedIntoId))
        }
    }

    suspend fun updateTrip(trip: TripEntity) = withContext(Dispatchers.IO) {
        tripDao.updateTrip(trip)
    }

    suspend fun updateTripAltitude(tripId: String, maxAlt: Double?, minAlt: Double?) = withContext(Dispatchers.IO) {
        val trip = tripDao.getTripById(tripId)
        if (trip != null && (trip.maxAltitudeM == null || trip.minAltitudeM == null) && (maxAlt != null || minAlt != null)) {
            tripDao.updateTrip(trip.copy(
                maxAltitudeM = maxAlt ?: trip.maxAltitudeM,
                minAltitudeM = minAlt ?: trip.minAltitudeM
            ))
        }
    }

    private val refuelDao = db.refuelEventDao()

    suspend fun insertRefuelEvent(e: RefuelEventEntity) = withContext(Dispatchers.IO) {
        refuelDao.insertRefuelEvent(e)
    }

    fun refuelEventsFlow(): Flow<List<RefuelEventEntity>> = refuelDao.refuelEventsFlow()

    suspend fun refuelEvents(): List<RefuelEventEntity> = withContext(Dispatchers.IO) {
        refuelDao.refuelEvents()
    }

    suspend fun calibrateRefuelEvent(idMs: Long, pumpL: Double) = withContext(Dispatchers.IO) {
        refuelDao.calibrate(idMs, pumpL)
    }

    suspend fun calibratedPumpFor(idMs: Long): Double? = withContext(Dispatchers.IO) {
        refuelDao.calibratedPumpFor(idMs)
    }

    suspend fun samplesSince(ts: Long, pids: List<String>): List<SampleRow> =
        withContext(Dispatchers.IO) {
            val expanded = pids.flatMap { p ->
                listOf(p, if (p.startsWith("01")) p.substring(2) else "01$p")
            }.distinct()
            sampleDao.samplesSince(ts, expanded)
        }

    suspend fun latestNumericFor(pid: String): Double? = withContext(Dispatchers.IO) {
        val alt = if (pid.startsWith("01")) pid.substring(2) else "01$pid"
        sampleDao.latestNumericFor(pid) ?: sampleDao.latestNumericFor(alt)
    }

    suspend fun samplesForTripPids(tripId: String, pids: List<String>): List<SampleRow> =
        withContext(Dispatchers.IO) {
            val expanded = pids.flatMap { p ->
                listOf(p, if (p.startsWith("01")) p.substring(2) else "01$p")
            }.distinct()
            sampleDao.samplesForTripPids(tripId, expanded)
        }

    suspend fun allTripsChronological(): List<TripEntity> = withContext(Dispatchers.IO) {
        tripDao.getAllTrips().reversed()
    }

    suspend fun insertSamples(samples: List<TelemetrySampleEntity>) = withContext(Dispatchers.IO) {
        if (samples.isNotEmpty()) {
            samples.chunked(500).forEach { chunk ->
                sampleDao.insertSamples(chunk)
            }
        }
    }

    suspend fun insertRawLogs(logs: List<RawLogEntity>) = withContext(Dispatchers.IO) {
        if (logs.isNotEmpty()) {
            logs.chunked(500).forEach { chunk ->
                rawLogDao.insertRawLogs(chunk)
            }
        }
    }

    suspend fun insertDiagnosticEvent(event: DiagnosticEventEntity) = withContext(Dispatchers.IO) {
        eventDao.insertEvent(event)
    }

    suspend fun runAiCarDoctorAnalysis(tripId: String): CarDoctorReport = withContext(Dispatchers.IO) {
        val trip = tripDao.getTripById(tripId) ?: throw IllegalArgumentException("Trip $tripId not found")
        val samples = getSamplesForTrip(tripId)
        val events = eventDao.getEventsForTrip(tripId)

        val report = ruleBasedEngine.analyzeTrip(trip, samples, events)

        // Store analysis in Room database
        // IST with its offset (owner mandate 2026-09-17). This used to be a literal 'Z' with no
        // timeZone set, i.e. device-local wall time LABELLED as UTC - a stamp that lied about its
        // own zone by five and a half hours.
        val nowUtc = com.example.data.RecordTime.stamp()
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

    suspend fun sampleCountForTrip(tripId: String): Int = withContext(Dispatchers.IO) {
        sampleDao.countSamplesForTrip(tripId)
    }

    /**
     * Removes copies of readings from the database and returns how many. Nothing is removed when fewer
     * readings would remain than the trip file holds ([fileRows], 1 % allowed for damaged rows).
     */
    suspend fun removeRepeatedSamples(tripId: String, fileRows: Int): Int = withContext(Dispatchers.IO) {
        db.withTransaction {
            val removed = sampleDao.deleteRepeatedSamples(tripId)
            val left = sampleDao.countSamplesForTrip(tripId)
            check(fileRows > 0 && left >= fileRows * 0.99) { "only $left of $fileRows readings would remain" }
            removed
        }
    }

    suspend fun deleteSamplesForTrip(tripId: String) = withContext(Dispatchers.IO) {
        sampleDao.deleteSamplesForTrip(tripId)
    }

    suspend fun deleteTrip(tripId: String) = withContext(Dispatchers.IO) {
        db.withTransaction {
            tripDao.releaseChildren(tripId)
            tripDao.deleteTripById(tripId)
        }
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
