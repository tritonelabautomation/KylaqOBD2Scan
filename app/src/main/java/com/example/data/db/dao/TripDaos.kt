package com.example.data.db.dao

import androidx.room.*
import com.example.data.db.entities.*
import kotlinx.coroutines.flow.Flow

@Dao
interface TripDao {
    @Query("SELECT * FROM trips ORDER BY startTimestamp DESC")
    fun getAllTripsFlow(): Flow<List<TripEntity>>

    @Query("SELECT * FROM trips ORDER BY startTimestamp DESC")
    suspend fun getAllTripsIncludingChildren(): List<TripEntity>

    @Query("SELECT * FROM trips WHERE mergedIntoId IS NULL ORDER BY startTimestamp DESC")
    suspend fun getAllTrips(): List<TripEntity>

    @Query("SELECT * FROM trips WHERE mergedIntoId = :parentId ORDER BY startTimestamp ASC")
    fun getChildrenFlow(parentId: String): Flow<List<TripEntity>>

    @Query("UPDATE trips SET mergedIntoId = :parentId WHERE id IN (:ids) AND mergedIntoId IS NULL")
    suspend fun linkChildren(ids: List<String>, parentId: String): Int

    @Query("UPDATE trips SET mergedIntoId = NULL WHERE mergedIntoId = :parentId")
    suspend fun releaseChildren(parentId: String)

    @Query("UPDATE trips SET mergedIntoId = NULL WHERE id = :childId AND mergedIntoId = :parentId")
    suspend fun releaseChild(parentId: String, childId: String): Int

    /** Hides a trip as deleted. Never touches a trip behind a merged one or one that has originals behind it. */
    @Query("UPDATE trips SET mergedIntoId = :mark WHERE id = :tripId AND mergedIntoId IS NULL AND NOT EXISTS (SELECT 1 FROM trips c WHERE c.mergedIntoId = :tripId)")
    suspend fun markDeleted(tripId: String, mark: String): Int

    @Query("UPDATE trips SET mergedIntoId = NULL WHERE id = :tripId AND mergedIntoId LIKE 'deleted:%'")
    suspend fun restoreDeleted(tripId: String): Int

    @Query("SELECT * FROM trips WHERE id = :tripId LIMIT 1")
    suspend fun getTripById(tripId: String): TripEntity?

    @Query("SELECT * FROM trips WHERE id = :tripId LIMIT 1")
    fun getTripByIdFlow(tripId: String): Flow<TripEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTrip(trip: TripEntity)

    @Update
    suspend fun updateTrip(trip: TripEntity)

    @Query("DELETE FROM trips WHERE id = :tripId")
    suspend fun deleteTripById(tripId: String)

    @Query("DELETE FROM trips")
    suspend fun deleteAllTrips()

    @Query("SELECT COUNT(*) FROM trips")
    suspend fun getTripCount(): Int
}

@Dao
interface TelemetrySampleDao {
    @Query(
        "SELECT timestamp, pid, numericValue FROM telemetry_samples " +
            "WHERE timestamp >= :ts AND pid IN (:pids) ORDER BY timestamp ASC"
    )
    suspend fun samplesSince(ts: Long, pids: List<String>): List<SampleRow>

    @Query(
        "SELECT timestamp, pid, numericValue FROM telemetry_samples " +
            "WHERE tripId = :tripId AND pid IN (:pids) ORDER BY timestamp ASC"
    )
    suspend fun samplesForTripPids(tripId: String, pids: List<String>): List<SampleRow>

    /** Match the odometer readings shown on cards without materializing a whole long trip. */
    @Query("SELECT timestamp, pid, numericValue FROM telemetry_samples WHERE tripId = :tripId AND pid IN ('A6', '01A6', 'a6', '01a6') AND numericValue IS NOT NULL AND numericValue >= 0 ORDER BY timestamp ASC, sequence ASC LIMIT 1")
    suspend fun firstOdometerForTrip(tripId: String): SampleRow?

    @Query("SELECT timestamp, pid, numericValue FROM telemetry_samples WHERE tripId = :tripId AND pid IN ('A6', '01A6', 'a6', '01a6') AND numericValue IS NOT NULL AND numericValue >= 0 ORDER BY timestamp DESC, sequence DESC LIMIT 1")
    suspend fun lastOdometerForTrip(tripId: String): SampleRow?

    /** Newest stored value of one PID: the odometer/level readout when no session is live. */
    @Query(
        "SELECT numericValue FROM telemetry_samples WHERE pid = :pid AND numericValue IS NOT NULL " +
            "ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun latestNumericFor(pid: String): Double?

    @Query("SELECT * FROM telemetry_samples WHERE tripId = :tripId ORDER BY sequence ASC")
    fun getSamplesForTripFlow(tripId: String): Flow<List<TelemetrySampleEntity>>

    @Query("SELECT * FROM telemetry_samples WHERE tripId = :tripId ORDER BY sequence ASC")
    suspend fun getSamplesForTrip(tripId: String): List<TelemetrySampleEntity>

    /** All values of a very long trip without the texts, which take most of the memory. */
    @Query(
        "SELECT id, tripId, timestamp, '' AS timestampUtc, '' AS ecuCanId, pid, '' AS parameterName, '' AS rawHex, " +
            "numericValue, '' AS displayValue, '' AS unit, '' AS quality, sequence, altitudeM " +
            "FROM telemetry_samples WHERE tripId = :tripId AND numericValue IS NOT NULL ORDER BY sequence ASC"
    )
    suspend fun getValuesForTrip(tripId: String): List<TelemetrySampleEntity>

    @Query("SELECT * FROM telemetry_samples WHERE tripId = :tripId AND pid = :pid ORDER BY sequence ASC")
    suspend fun getSamplesForPid(tripId: String, pid: String): List<TelemetrySampleEntity>

    /** Trend projection: only the PIDs the cross-trip trend charts need, for several trips. */
    @Query(
        "SELECT * FROM telemetry_samples WHERE tripId IN (:tripIds) AND pid IN (:pids) " +
            "ORDER BY tripId ASC, sequence ASC"
    )
    suspend fun getSamplesForTrips(tripIds: List<String>, pids: List<String>): List<TelemetrySampleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSamples(samples: List<TelemetrySampleEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSample(sample: TelemetrySampleEntity)

    @Query("SELECT COUNT(*) FROM telemetry_samples WHERE tripId = :tripId")
    suspend fun countSamplesForTrip(tripId: String): Int

    /**
     * Keeps one row of every reading of a trip: the oldest, but one with an altitude if there is any.
     * Copies have the same time stamp, PID, ECU and bytes; the decoded value may be rounded differently.
     */
    @Query(
        "DELETE FROM telemetry_samples WHERE tripId = :tripId AND id NOT IN (" +
            "SELECT MIN((altitudeM IS NULL) * 1000000000000 + id) % 1000000000000 FROM telemetry_samples " +
            "WHERE tripId = :tripId GROUP BY timestampUtc, pid, ecuCanId, rawHex)"
    )
    suspend fun deleteRepeatedSamples(tripId: String): Int

    @Query("DELETE FROM telemetry_samples WHERE tripId = :tripId")
    suspend fun deleteSamplesForTrip(tripId: String)

    @Query("DELETE FROM telemetry_samples")
    suspend fun deleteAllSamples()

    @Query("SELECT COUNT(*) FROM telemetry_samples")
    suspend fun getTotalSampleCount(): Int
}

@Dao
interface RawLogDao {
    @Query("SELECT * FROM raw_logs WHERE tripId = :tripId ORDER BY timestamp ASC")
    fun getRawLogsForTripFlow(tripId: String): Flow<List<RawLogEntity>>

    @Query("SELECT * FROM raw_logs WHERE tripId = :tripId ORDER BY timestamp ASC")
    suspend fun getRawLogsForTrip(tripId: String): List<RawLogEntity>

    @Query("SELECT * FROM raw_logs WHERE tripId = :tripId AND category = :category ORDER BY timestamp ASC")
    suspend fun getRawLogsByCategory(tripId: String, category: String): List<RawLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRawLogs(logs: List<RawLogEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRawLog(log: RawLogEntity)

    @Query("DELETE FROM raw_logs WHERE tripId = :tripId")
    suspend fun deleteRawLogsForTrip(tripId: String)

    @Query("DELETE FROM raw_logs")
    suspend fun deleteAllRawLogs()

    @Query("SELECT COUNT(*) FROM raw_logs")
    suspend fun getTotalRawLogCount(): Int
}

@Dao
interface DiagnosticEventDao {
    @Query("SELECT * FROM diagnostic_events WHERE tripId = :tripId ORDER BY timestamp ASC")
    fun getEventsForTripFlow(tripId: String): Flow<List<DiagnosticEventEntity>>

    @Query("SELECT * FROM diagnostic_events WHERE tripId = :tripId ORDER BY timestamp ASC")
    suspend fun getEventsForTrip(tripId: String): List<DiagnosticEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvents(events: List<DiagnosticEventEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: DiagnosticEventEntity)

    @Query("DELETE FROM diagnostic_events WHERE tripId = :tripId")
    suspend fun deleteEventsForTrip(tripId: String)

    @Query("DELETE FROM diagnostic_events")
    suspend fun deleteAllEvents()
}

@Dao
interface AiAnalysisDao {
    @Query("SELECT * FROM ai_analyses WHERE tripId = :tripId LIMIT 1")
    fun getAnalysisForTripFlow(tripId: String): Flow<AiAnalysisEntity?>

    @Query("SELECT * FROM ai_analyses WHERE tripId = :tripId LIMIT 1")
    suspend fun getAnalysisForTrip(tripId: String): AiAnalysisEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAnalysis(analysis: AiAnalysisEntity)

    @Query("DELETE FROM ai_analyses WHERE tripId = :tripId")
    suspend fun deleteAnalysisForTrip(tripId: String)

    @Query("DELETE FROM ai_analyses")
    suspend fun deleteAllAnalyses()
}

/** Projection for since-refuel aggregation: only the columns the integrator reads. */
data class SampleRow(val timestamp: Long, val pid: String, val numericValue: Double?)

@Dao
interface RefuelEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRefuelEvent(e: RefuelEventEntity)

    @Query("SELECT * FROM refuel_events ORDER BY tsEndMs DESC")
    fun refuelEventsFlow(): Flow<List<RefuelEventEntity>>

    @Query("SELECT * FROM refuel_events ORDER BY tsEndMs DESC")
    suspend fun refuelEvents(): List<RefuelEventEntity>

    @Query("UPDATE refuel_events SET calibratedPumpL = :pumpL WHERE idMs = :idMs")
    suspend fun calibrate(idMs: Long, pumpL: Double)

    /** Pump litres a receipt already matched to this event: a rewrite must never drop them. */
    @Query("SELECT calibratedPumpL FROM refuel_events WHERE idMs = :idMs")
    suspend fun calibratedPumpFor(idMs: Long): Double?
}
