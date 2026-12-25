package com.example.data

import android.content.Context
import com.example.data.db.TripRepository
import com.example.data.db.entities.RawLogEntity
import com.example.data.db.entities.TelemetrySampleEntity
import com.example.data.db.entities.TripEntity
import com.example.model.Direction
import com.example.model.RecordingMetadata
import com.example.model.ResponseStatus
import com.example.model.SynchronizedSample
import com.example.model.TransactionRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class SavedRecording(
    val metadata: RecordingMetadata,
    val transactionCount: Int,
    val transactionCsvFile: File,
    val samplesCsvFile: File,
    val jsonFile: File,
    val rawLogFile: File?,
    val zipFile: File? = null,
    /** Files that could not be written. The trip is only finished when this is empty. */
    val notWritten: List<String> = emptyList()
)

/**
 * Manages active recording lifecycle and saved sessions storage, backed by Room database and file system
 */
class RecordingManager(
    private val context: Context,
    private val rawLogManager: RawLogManager,
    val tripRepository: TripRepository = TripRepository(context)
) {

    val recordingsDir: File = File(context.filesDir, "recordings").apply {
        if (!exists()) mkdirs()
    }

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _currentSessionMetadata = MutableStateFlow<RecordingMetadata?>(null)
    val currentSessionMetadata: StateFlow<RecordingMetadata?> = _currentSessionMetadata.asStateFlow()

    private val _currentTransactions = MutableStateFlow<List<TransactionRecord>>(emptyList())
    val currentTransactions: StateFlow<List<TransactionRecord>> = _currentTransactions.asStateFlow()

    private val _savedRecordings = MutableStateFlow<List<SavedRecording>>(emptyList())

    // OWNER BUG 2026-09-16: a recording ran 99 minutes against a SILENT link (ignition
    // off / adapter hung) and then died as another "unsaved session" corpse. Watchdog:
    // while recording, if no ECU line arrives for SILENT_LIMIT_MS, auto-stop AND SAVE,
    // so a dead link can never again eat a trip or burn an hour of nothing.
    @Volatile private var lastRxAtMs: Long = 0L
    private var watchdogJob: kotlinx.coroutines.Job? = null

    /** Last moment the engine was running in this trip. The 120 minutes of [SessionRecoveryPolicy] count from here. */
    @Volatile private var lastEngineOnMs: Long = 0L
    /** This trip has parts from before a stop or a restart of the app. */
    @Volatile private var continued = false
    /** Trip the user stopped and that is still being saved: it must not be continued. */
    @Volatile private var closedByUser: String? = null
    private val sessionLock = Any()
    private val finalizeMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile private var repairDone = false
    private val failedNow = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Called when a trip starts; true when an earlier trip goes on. */
    var onTripStart: ((continued: Boolean) -> Unit)? = null
    private val _autoStopNotice = MutableStateFlow<String?>(null)
    val autoStopNotice: StateFlow<String?> = _autoStopNotice.asStateFlow()
    val savedRecordings: StateFlow<List<SavedRecording>> = _savedRecordings.asStateFlow()

    private val activeTransactionList = mutableListOf<TransactionRecord>()
    private val activeSampleList = mutableListOf<SynchronizedSample>()
    private var currentSample = SynchronizedSample(
        timestampUtc = "",
        timestampMonotonic = 0L
    )

    private var sessionStartTimestamp = 0L

    /**
     * Manager-owned scope for the watchdog, the initial Room insert and background recovery.
     * It used to be a fresh `CoroutineScope(Dispatchers.IO)` per launch - unmanaged, uncancelled,
     * and invisible to tests. One scope means one place to cancel and one place to look.
     */
    private val managerScope =
        CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /**
     * Restart-refuel candidate (owner 2026-09-19: "when restart my car after refuel obviously you
     * can scan what is fuel % before start and after start ... you can popup in the app fuel
     * change detection do you want to add receipt"). The pump visit happens engine-off, between
     * sessions; the FIRST valid fuel-level row after the restart is the "after" half against the
     * persisted stamp - so the event is written and the receipt prompt raised the moment the car
     * starts, not silently at session end.
     */
    data class RestartRefuel(
        /** Also the event id and the restart row's own IST instant (window end). */
        val idMs: Long,
        val tsStartMs: Long,
        val levelBeforePct: Double,
        val levelAfterPct: Double,
        /** Level-rise estimate from tank capacity - labelled estimated everywhere, never pump truth. */
        val estLitres: Double,
        val odoKm: Double?
    )

    private val _restartRefuel = MutableStateFlow<RestartRefuel?>(null)
    val restartRefuel: StateFlow<RestartRefuel?> = _restartRefuel

    /** Armed per session; collects initial level samples to compute a robust median before evaluating. */
    @Volatile
    private var restartLevelCheckArmed = false
    private val startupLevelSamples = mutableListOf<Pair<Long, Double>>()

    fun clearRestartRefuel() { _restartRefuel.value = null }

    /**
     * The crash-proof journal (owner 2026-09-17: "it never ever loose the logs").
     * Every OBD transaction is appended here AND FLUSHED before `recordTransaction` returns, so a
     * process kill costs at most the row in flight instead of the whole drive.
     */
    val journal: SessionJournal = SessionJournal(File(recordingsDir, "journal"))

    private val _journalRecovery = MutableStateFlow<RecoverySummary?>(null)

    /** Result of the automatic recovery that runs on app start. Null = nothing was pending. */
    val journalRecovery: StateFlow<RecoverySummary?> = _journalRecovery.asStateFlow()

    private val _recoveryRunning = MutableStateFlow(false)
    val recoveryRunning: StateFlow<Boolean> = _recoveryRunning.asStateFlow()

    init {
        // KILL-AUDIT FIX C: this constructor runs inside AppContainer.init, which MainViewModel
        // triggers on the MAIN thread - and loadSavedRecordings() walks every session directory
        // parsing JSON. As trips pile up that is seconds of disk IO on the UI thread, and Android
        // kills even a foreground process for an ANR. Load on the manager's IO scope instead; the
        // trip list is a StateFlow, so the UI simply receives it a moment later.
        managerScope.launch { loadSavedRecordings() }
    }

    companion object {
        const val SILENT_LIMIT_MS: Long = 5 * 60_000L

        /** A day of driving needs up to about 2 GB while it is saved. */
        const val LOW_STORAGE_BYTES: Long = 3_000_000_000L

        /** A saved trip that ends this much before its journal or raw log was cut off. */
        const val CUT_MS: Long = 60_000L

        /** Pure so the watchdog rule is testable: silent only counts once a first RX existed. */
        fun shouldAutoStop(lastRxMs: Long, nowMs: Long, silentLimitMs: Long = SILENT_LIMIT_MS): Boolean =
            lastRxMs > 0L && nowMs - lastRxMs > silentLimitMs

        /**
         * The wide-row merge: one OBD answer folded into the current synchronized sample, taking
         * that line's own stamp.
         *
         * Pure and public for two reasons. It is the single definition of how a sample row is
         * built, and [recoverJournalSession] has to REPLAY it over the journaled transactions
         * when a killed session left no usable samples file - so a recovered trip gets exactly
         * the rows the live recorder would have written, not an approximation of them.
         */
        fun mergeSample(current: SynchronizedSample, tx: TransactionRecord): SynchronizedSample {
            val base = current.copy(
                timestampUtc = tx.timestampUtc,
                timestampMonotonic = tx.timestampMonotonic
            )
            return when (tx.pid.uppercase()) {
                "0C" -> base.copy(rpm = tx.decodedValue)
                "0D" -> base.copy(speedKmh = tx.decodedValue)
                "04" -> base.copy(engineLoadPct = tx.decodedValue)
                "0B" -> base.copy(mapKpa = tx.decodedValue)
                "11" -> base.copy(throttlePct = tx.decodedValue)
                "49" -> base.copy(acceleratorPct = tx.decodedValue)
                "05" -> base.copy(coolantC = tx.decodedValue)
                "0F" -> base.copy(iatC = tx.decodedValue)
                "46" -> base.copy(ambientC = tx.decodedValue)
                "9D" -> base.copy(fuelRateGs = tx.decodedValue)
                "62" -> base.copy(engineTorquePct = tx.decodedValue)
                "42" -> base.copy(voltageV = tx.decodedValue)
                "6D" -> base.copy(fuelPressureRaw = tx.rawPayload)
                "70" -> base.copy(boostPressureRaw = tx.rawPayload)
                else -> base
            }
        }

        /** Which of a sample's channels PID [pid] fills. Pure; mirrors [mergeSample]. */
        fun sampleFieldForPid(pid: String): String? = when (pid.uppercase()) {
            "0C" -> "rpm"
            "0D" -> "speedKmh"
            "04" -> "engineLoadPct"
            "0B" -> "mapKpa"
            "11" -> "throttlePct"
            "49" -> "acceleratorPct"
            "05" -> "coolantC"
            "0F" -> "iatC"
            "46" -> "ambientC"
            "9D" -> "fuelRateGs"
            "62" -> "engineTorquePct"
            "42" -> "voltageV"
            "6D" -> "fuelPressureRaw"
            "70" -> "boostPressureRaw"
            else -> null
        }
    }

    fun startRecording(
        vehicleName: String = "Škoda Kylaq 1.0 TSI (EA211)",
        vehicleId: String? = null,  // CRITICAL FIX: VehicleId for proper DTC/trip association
        profileName: String = "India-Market 1.0 TSI",
        adapterName: String = "ELM327 v1.5 Bluetooth Classic",
        protocolName: String = "ISO 15765-4 CAN 11-bit 500kbps"
    ): RecordingMetadata? {
        // Two supervisors run the auto-record rule now - MainViewModel while the UI is open and
        // ObdKeepAliveService for as long as the process lives - so both can see "engine on, nothing
        // recording" on the same tick. Without this guard the second START would orphan-save the
        // first session and open a new one, shredding one drive into two trips. The session that is
        // already open is the truth; the caller is told there was nothing to do.
        _currentSessionMetadata.value?.let { live ->
            if (_isRecording.value) return live
        }

        // DATA-LOSS FIX 1 (owner 2026-09-17). This method used to call clear() on both RAM lists
        // unconditionally, so a second START - auto-reconnect, screen re-entry, a retry after a
        // dropped link - threw the whole previous session away without writing a byte of it. Any
        // session still in RAM is now persisted BEFORE the lists are cleared, and the snapshot is
        // taken under the same lock so the two cannot interleave.
        val orphanMeta = _currentSessionMetadata.value
        val orphanTx: List<TransactionRecord>
        val orphanSamples: List<SynchronizedSample>
        synchronized(activeTransactionList) {
            orphanTx = activeTransactionList.toList()
            orphanSamples = activeSampleList.toList()
            activeTransactionList.clear()
            activeSampleList.clear()
            currentSample = SynchronizedSample(timestampUtc = "", timestampMonotonic = 0L)
        }
        if (orphanMeta != null && orphanTx.isNotEmpty()) {
            // Defence in depth. The guard above means a live session never reaches this point, so
            // this fires only when the two state flows have diverged - a stopRecording() abandoned
            // part-way leaves _isRecording false with the metadata and the RAM lists still set. The
            // snapshot was taken under the same lock that clears the lists, so it cannot race the
            // new session, and finalizeSession is suspend (Room) while startRecording is called from
            // the main thread, so it runs on the manager scope.
            managerScope.launch {
                runCatching { finalizeSession(orphanMeta, orphanTx, orphanSamples, null, recovered = false) }
                    .onFailure { android.util.Log.e("RecordingManager", "orphan session save failed", it) }
            }
        }

        val sessionId = UUID.randomUUID().toString().take(8)
        sessionStartTimestamp = System.currentTimeMillis()
        // IST with its offset - owner mandate 2026-09-17: "For all records use IST time only no
        // UTC." The field is still called startTimeUtc because trip JSON, Room and every existing
        // backup use that key; the VALUE is now local time that says which zone it is in.
        val startStamp = RecordTime.stamp(sessionStartTimestamp)

        val defaultName = "Kylaq Run ${RecordTime.display(sessionStartTimestamp)}"

        val metadata = RecordingMetadata(
            sessionId = sessionId,
            sessionName = defaultName,
            vehicle = vehicleName,
            vehicleId = vehicleId,
            profile = profileName,
            adapter = adapterName,
            protocol = protocolName,
            canBitrate = "500 kbps",
            startTimeUtc = startStamp
        )

        _currentSessionMetadata.value = metadata
        _currentTransactions.value = emptyList()
        _isRecording.value = true
        restartLevelCheckArmed = true
        synchronized(startupLevelSamples) {
            startupLevelSamples.clear()
        }
        _autoStopNotice.value = null
        startWatchdog()

        rawLogManager.startFileLogging(sessionId)

        // DATA-LOSS FIX 2. Open the journal BEFORE the first OBD line can arrive, so the very
        // first transaction is already on disk. If the journal cannot be opened the recording
        // still runs - but the owner is told that this drive is not crash-protected, instead of
        // finding out after the kill.
        if (!journal.open(metadata)) {
            _autoStopNotice.value =
                "WARNING: could not open the crash journal (${journal.lastFailureReason}). This " +
                "recording is not kill-protected - check free storage."
        }

        warnIfStorageLow()
        continued = false
        onTripStart?.invoke(false)

        // Asynchronously insert initial Trip record in Room
        managerScope.launch {
            // QA H2: uncaught Room exception here would crash the process mid-recording.
            runCatching {
                tripRepository.insertTrip(
                    TripEntity(
                        id = sessionId,
                        title = defaultName,
                        vehicleName = vehicleName,
                        adapterName = adapterName,
                        protocolName = protocolName,
                        startTimeUtc = startStamp,
                        startTimestamp = sessionStartTimestamp,
                        status = "RECORDING"
                    )
                )
            }.onFailure { android.util.Log.e("RecordingManager", "initial trip insert failed", it) }
        }

        return metadata
    }

    /**
     * Stops and saves a trip after [SILENT_LIMIT_MS] without an answer from the car. The save runs in
     * its own job: stopRecording cancels this one.
     */
    private fun startWatchdog() {
        lastRxAtMs = System.currentTimeMillis()
        lastEngineOnMs = lastRxAtMs
        watchdogJob?.cancel()
        watchdogJob = managerScope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(20_000L)
                if (_isRecording.value && shouldAutoStop(lastRxAtMs, System.currentTimeMillis())) {
                    _autoStopNotice.value = "No answer from the car for 5 min. The trip is saved."
                    managerScope.launch {
                        runCatching { stopRecording(continuable = true) }
                            .onFailure { android.util.Log.e("RecordingManager", "watchdog save failed", it) }
                    }
                    break
                }
            }
        }
    }

    private fun warnIfStorageLow() {
        val free = runCatching { recordingsDir.usableSpace }.getOrDefault(0L)
        if (free in 1L until LOW_STORAGE_BYTES) {
            _autoStopNotice.value = "Only ${free / 1_000_000} MB of storage is free. A long trip may not fit: please free some space."
        }
    }

    /** Wall-clock age of the open session, for the auto-record young-session guard. */
    fun currentSessionAgeMs(nowMs: Long = System.currentTimeMillis()): Long? =
        _currentSessionMetadata.value?.let {
            nowMs - (RecordTime.parseMillis(it.startTimeUtc) ?: nowMs)
        }

    /**
     * Resumes a session a process death cut off, in the same journal files, instead of
     * opening a new one (owner 2026-09-21: "you see what it did to my 31km trip nothing
     * logged" - every mid-drive death used to finalize the live journal as its own
     * "Recovered Run" and the restart began a brand-new session, shredding one drive
     * into one trip per death). The rows the previous process journaled are reloaded
     * wall-anchored, so the finalized trip carries every leg: RAM lists of this process
     * start empty and finalizeSession trusts them. Reloaded rows keep wall millis in the
     * monotonic column while rows recorded after the resume keep uptime - harmless by
     * construction, because the trip window and every stored stamp come from IST stamps
     * (see [SessionRecoveryPolicy.wallEpochMs]).
     */
    fun resumeRecording(sessionId: String): RecordingMetadata? {
        if (_isRecording.value) return _currentSessionMetadata.value
        val meta = journal.readMeta(sessionId)
        if (meta.isEmpty()) return null
        val openedMs = meta["startEpochMillis"]?.toLongOrNull()
            ?: RecordTime.parseMillis(meta["startTime"])
            ?: System.currentTimeMillis()
        // A trip that was saved already may have been renamed.
        val savedName = File(recordingsDir, "session_$sessionId/$sessionId.json").takeIf { it.exists() }
            ?.let { f -> runCatching { SessionJsonReader.readMetadata(f.reader())?.sessionName }.getOrNull() }
        val metadata = RecordingMetadata(
            sessionId = sessionId,
            sessionName = (savedName ?: meta["sessionName"])?.takeIf { it.isNotBlank() }
                ?: "Kylaq Run " + RecordTime.display(openedMs),
            vehicle = meta["vehicle"]?.ifBlank { null } ?: "Škoda Kylaq 1.0 TSI (EA211)",
            vehicleId = meta["vehicleId"]?.ifBlank { null },
            profile = meta["profile"]?.ifBlank { null } ?: "India-Market 1.0 TSI",
            adapter = meta["adapter"]?.ifBlank { null } ?: "ELM327 v1.5 Bluetooth Classic",
            protocol = meta["protocol"]?.ifBlank { null } ?: "ISO 15765-4 CAN 11-bit 500kbps",
            canBitrate = meta["canBitrate"]?.ifBlank { null } ?: "500 kbps",
            startTimeUtc = RecordTime.stamp(openedMs)
        )
        // Saved at the stop, so the last fuel level is from this trip: the tank may be fuller now.
        val savedAtStop = journal.finishedFile(sessionId).exists()
        if (!journal.resume(metadata)) return null
        // Only the end is needed: STOP builds the trip from the whole journal.
        val reloaded = CsvExporter.readLastTransactions(journal.txFile(sessionId), 200).map { tx ->
            val wall = SessionRecoveryPolicy.wallEpochMs(tx.timestampUtc, tx.timestampMonotonic)
            if (wall == tx.timestampMonotonic) tx else tx.copy(timestampMonotonic = wall)
        }
        synchronized(activeTransactionList) {
            activeTransactionList.clear()
            activeSampleList.clear()
            activeTransactionList.addAll(reloaded)
            val replayed = SessionRecoveryPolicy.replaySamples(
                transactions = reloaded,
                seed = SynchronizedSample(timestampUtc = "", timestampMonotonic = 0L),
                merge = { acc, tx -> mergeSample(acc, tx).copy(altitudeM = tx.altitudeM) }
            )
            activeSampleList.addAll(replayed)
            currentSample = replayed.lastOrNull()
                ?: SynchronizedSample(timestampUtc = "", timestampMonotonic = 0L)
        }
        _currentSessionMetadata.value = metadata
        _isRecording.value = true
        synchronized(startupLevelSamples) { startupLevelSamples.clear() }
        restartLevelCheckArmed = savedAtStop
        continued = true
        _autoStopNotice.value = null
        warnIfStorageLow()
        startWatchdog()
        runCatching { rawLogManager.startFileLogging(sessionId) }
        onTripStart?.invoke(true)
        return metadata
    }

    /**
     * The auto-record supervisors' single entry point: a drive cut off inside the resume
     * window continues in its own session; anything older starts fresh. One drive, one
     * trip, across any number of process deaths.
     */
    suspend fun startOrResumeRecording(): RecordingMetadata? = withContext(Dispatchers.IO) {
        val last = journal.newestSession()?.takeIf { id ->
            id != closedByUser && journal.canContinue(id, System.currentTimeMillis()) &&
                // Deleted or merged in the meantime: a saved trip must still be there on its own.
                (!journal.finishedFile(id).exists() || File(recordingsDir, "session_$id/$id.json").exists()) &&
                runCatching { tripRepository.getTripById(id)?.mergedIntoId }.getOrNull() == null
        }
        synchronized(sessionLock) {
            if (_isRecording.value) _currentSessionMetadata.value
            else last?.let { resumeRecording(it) } ?: startRecording()
        }
    }

    fun recordGpsPoint(pt: GpsRoutePoint) {
        if (!_isRecording.value) return
        journal.appendRoutePoint(pt)
    }

    /** Tyre readings of the running trip [tripId]. Ignored once that trip has ended. */
    fun recordTyreRows(tripId: String, rows: List<String>) {
        if (!_isRecording.value || _currentSessionMetadata.value?.sessionId != tripId) return
        journal.appendTyreRows(tripId, rows)
    }

    fun recordTransaction(tx: TransactionRecord) {
        if (!_isRecording.value) return

        // Restart-refuel check: buffer startup level rows to compute median and filter cranking spikes/slosh.
        val normPid = com.example.analysis.TripFuelSummary.normalizePidKey(tx.pid)
        if (restartLevelCheckArmed &&
            normPid == com.example.analysis.RefuelEventDetector.PID_LEVEL &&
            tx.decodedValue != null
        ) {
            val ts = RecordTime.instantOf(tx.timestampMonotonic, tx.timestampUtc)
                ?: tx.timestampMonotonic
            val levelVal = tx.decodedValue
            var samplesToEvaluate: List<Pair<Long, Double>>? = null
            synchronized(startupLevelSamples) {
                if (restartLevelCheckArmed) {
                    startupLevelSamples.add(ts to levelVal)
                    if (startupLevelSamples.size >= 4) {
                        restartLevelCheckArmed = false
                        samplesToEvaluate = startupLevelSamples.toList()
                    }
                }
            }
            samplesToEvaluate?.let { samples ->
                val sortedVals = samples.map { it.second }.sorted()
                val mid = sortedVals.size / 2
                val medianLevel = if (sortedVals.size % 2 == 1) sortedVals[mid] else (sortedVals[mid - 1] + sortedVals[mid]) / 2.0
                val firstTs = samples.first().first
                maybeFlagRestartRefuel(firstTs, medianLevel)
            }
        }

        val journaled: TransactionRecord
        val row: SynchronizedSample
        synchronized(activeTransactionList) {
            // GPS altitude per OBD line (owner 2026-09-16: "why altitude is missing in
            // trend and trip logs?"): stamp at intake so EVERY persisted sample row
            // carries the elevation of its own moment; null when no accuracy-gated
            // fix exists at that instant - gaps stay gaps.
            val stamped = tx.copy(altitudeM = com.example.di.AppContainer.currentAltitudeM())
            // Requests and errors are rows too, but only an answer shows that the car is awake.
            if (tx.direction == com.example.model.Direction.RX && tx.responseStatus == com.example.model.ResponseStatus.OK) {
                lastRxAtMs = System.currentTimeMillis()
                if (tx.pid == "0C" && (tx.decodedValue ?: 0.0) > com.example.service.AutoRecordPolicy.ENGINE_RUNNING_RPM) {
                    lastEngineOnMs = lastRxAtMs
                }
            }

            // FIX OOM: Ring buffer of 200 items for UI live monitor instead of unbounded array
            if (activeTransactionList.size >= 200) {
                activeTransactionList.removeAt(0)
            }
            activeTransactionList.add(stamped)
            _currentTransactions.value = activeTransactionList.toList()

            // Wide-row merge, extracted to the pure companion RecordingManager.mergeSample so
            // journal recovery replays the identical rows.
            val updated = mergeSample(currentSample, stamped)
            // Per-sample GPS altitude for the trip log (owner 2026-09-15). Stamped on every
            // row so the samples CSV carries the elevation profile; null when no accuracy-gated
            // fix with altitude exists at that moment - never the 0.0 default.
            val withAltitude = updated.copy(
                altitudeM = com.example.di.AppContainer.currentAltitudeM()
            )
            currentSample = withAltitude
            if (activeSampleList.size >= 200) {
                activeSampleList.removeAt(0)
            }
            activeSampleList.add(withAltitude)
            journaled = stamped
            row = withAltitude
        }

        // DATA-LOSS FIX 3 - the whole point of this change. The transaction is appended to the
        // on-disk journal and FLUSHED before this call returns, so a process kill after this line
        // costs at most one row instead of the entire drive. Outside the list lock: file I/O must
        // never hold the lock the UI reads through.
        _currentSessionMetadata.value?.let { meta ->
            journal.appendTransaction(meta, journaled)
            journal.appendSample(row)
        }
    }

    /**
     * Ends and saves the trip.
     *
     * @param continuable the trip ended by itself (engine off, no data). It goes on in the same trip when
     *                    the engine starts again within 120 minutes, like the car's own "since start" display.
     */
    suspend fun stopRecording(continuable: Boolean = false): SavedRecording? = withContext(Dispatchers.IO) {
        val endTimestamp = System.currentTimeMillis()
        val txList: List<TransactionRecord>
        val sampleList: List<SynchronizedSample>
        val metadata: RecordingMetadata
        val rawLogFile: File?
        val engineOnMs: Long
        val hasEarlierPart: Boolean
        // Taken in one step: two supervisors may stop the same trip, and the engine may start again
        // while the trip is still being saved.
        synchronized(sessionLock) {
            metadata = _currentSessionMetadata.value ?: return@withContext null
            watchdogJob?.cancel()
            metadata.endTimeUtc = RecordTime.stamp(endTimestamp)
            engineOnMs = lastEngineOnMs
            hasEarlierPart = continued
            if (!continuable) closedByUser = metadata.sessionId
            _isRecording.value = false
            _currentSessionMetadata.value = null
            synchronized(activeTransactionList) {
                txList = activeTransactionList.toList()
                sampleList = activeSampleList.toList()
            }
            rawLogFile = rawLogManager.stopFileLogging()
            // Every row was flushed when it was written.
            journal.close()
        }
        finalizeMutex.lock()
        try {

        // DATA-LOSS FIX 4. A clean STOP closes the journal with its `.finished` marker, which is
        // what tells the next app start "this one is done, do not rebuild it".
        //
        // The journal holds the whole trip, RAM only the last 200 rows. It is read row by row: a day
        // of driving does not fit in memory as a list.
        val journalTx = TripRows.transactions(journal.txFile(metadata.sessionId))
        val journalSamples = TripRows.samples(journal.sampleFile(metadata.sessionId))
        val effectiveTx = if (journalTx.size >= txList.size) journalTx else TripRows.of(txList)
        val effectiveSamples = when {
            journalSamples.size >= effectiveTx.size -> journalSamples
            effectiveTx === journalTx -> TripRows.replayed(journalTx)
            else -> TripRows.of(sampleList)
        }
        val journalFailures = journal.writeFailures
        if (journalFailures > 0) {
            _autoStopNotice.value =
                "Saved, but $journalFailures journal write(s) failed (${journal.lastFailureReason}). " +
                "The crash journal was incomplete for part of this drive - check free storage."
        }

        // The live altitude only knows the part since the last start.
        val saved = finalizeSession(
            metadata = metadata,
            txList = effectiveTx,
            sampleList = effectiveSamples,
            rawLogFile = rawLogFile,
            recovered = false,
            useLiveAltitude = !hasEarlierPart
        )
        val missing = saved?.let { it.notWritten + missingParts(metadata.sessionId, it.transactionCount) }.orEmpty()
        if (missing.isNotEmpty()) {
            _autoStopNotice.value = "The trip is not saved completely (${missing.distinct().joinToString()}). " +
                "Its readings are kept and it is saved again at the next start of the app. Check the free storage."
        }
        // The marker comes after the trip is saved: a kill before this line leaves the journal
        // unfinished and recovery rebuilds the trip. No marker either when the trip already goes on.
        synchronized(sessionLock) {
            if (SessionRecoveryPolicy.finishedMarkerAllowed(saved != null && missing.isEmpty()) &&
                _currentSessionMetadata.value?.sessionId != metadata.sessionId
            ) {
                journal.markFinished(metadata.sessionId, endTimestamp, engineOnMs.takeIf { continuable })
            }
            if (closedByUser == metadata.sessionId && saved != null) closedByUser = null
        }
        loadSavedRecordings()
        saved
        } finally {
            finalizeMutex.unlock()
        }
    }

    // ── Session finalization (shared by STOP, orphan save and crash recovery) ──────────
    //
    // One code path writes a trip: the two CSVs, the session JSON, the ZIP bundle, the Room trip
    // row, the Room telemetry rows and the AI analysis. STOP used to own it, raw-log recovery had
    // a near-copy of it, and the two had already drifted (recovery wrote an empty samples CSV and
    // skipped the altitude/voltage extremes). Three callers, one implementation.

    /**
     * Writes a session's files and Room rows.
     *
     * @param recovered true when the session was rebuilt after the process died, so the trip says
     *                  so in its adapter field instead of pretending it ended with a clean STOP.
     * @param useLiveAltitude false for a merge: the live GPS altitude belongs to the last recording,
     *                        not to the older trips being merged.
     * @return the saved recording, or null when [txList] holds nothing worth saving.
     */
    internal suspend fun finalizeSession(
        metadata: RecordingMetadata,
        txList: List<TransactionRecord>,
        sampleList: List<SynchronizedSample>,
        rawLogFile: File?,
        recovered: Boolean,
        useLiveAltitude: Boolean = true
    ): SavedRecording? = finalizeSession(metadata, TripRows.of(txList), TripRows.of(sampleList), rawLogFile, recovered, useLiveAltitude)

    internal suspend fun finalizeSession(
        metadata: RecordingMetadata,
        txList: TripRows<TransactionRecord>,
        sampleList: TripRows<SynchronizedSample>,
        rawLogFile: File?,
        recovered: Boolean,
        useLiveAltitude: Boolean = true
    ): SavedRecording? {
        val stats = TripStats().also { st -> txList.read { rows -> rows.forEach(st::add) } }
        if (stats.rows == 0) return null
        val sampleStats = SampleStats().also { st -> sampleList.read { rows -> rows.forEach(st::add) } }
        val notWritten = mutableListOf<String>()
        fun failed(what: String, e: Throwable) {
            notWritten += what
            android.util.Log.e("RecordingManager", "$what not saved for ${metadata.sessionId}", e)
        }
        val sessionId = metadata.sessionId

        // The trip window is the DATA window: first row to last row. Deriving it here rather than
        // passing it in means every caller - STOP, an orphaned restart, journal recovery, raw-log
        // recovery - reports the same thing, and no caller can hand over a window that disagrees
        // with the rows it just handed over. The instant comes from each row's IST STAMP, not from
        // the monotonic column: that column is SystemClock.elapsedRealtime() (uptime since boot),
        // and reading it as an epoch put every trip's Room window around 1970 - which is how a
        // same-day recovered drive earned the "recorded by an older build" altitude footnote
        // (owner 2026-09-20: "Altitude still not logging in").
        val startTimestamp = stats.startMs
            ?: RecordTime.parseMillis(metadata.startTimeUtc)?.takeIf { it in RecordTime.MIN_PLAUSIBLE_EPOCH_MS..RecordTime.MAX_PLAUSIBLE_EPOCH_MS }
            ?: System.currentTimeMillis()
        val endTimestamp = stats.endMs ?: (startTimestamp + 1000L)
        val endStamp = RecordTime.stamp(endTimestamp)

        // GPS altitude window for this trip (owner 2026-09-15 fix: altitude was captured live but
        // never persisted - the trip summary showed an honest "-- m" blank). Null only when the
        // recording never had an accuracy-gated GPS fix with altitude; never 0.0, never invented.
        // KILL-AUDIT FIX B: the live GPS accumulator is RAM - a kill empties it, so a RECOVERED
        // trip used to show "-- m" even though every journaled sample row carries its altitude_m.
        // Fall back to reducing the persisted rows through the same plausibility gate; null only
        // when no row ever held an altitude. Never invented, never lost.
        val liveAlt = if (useLiveAltitude) com.example.di.AppContainer.tripAltitudeStats() else null
        val journalRoute = journal.routeFile(sessionId)
        val routePtsAlts = if (journalRoute.exists() && journalRoute.length() > 0) {
            GpxExporter.readRoutePointsFromCsv(journalRoute).mapNotNull { it.altitudeM }
        } else emptyList()

        val altStats = if (liveAlt != null && liveAlt.sampleCount > 0) {
            liveAlt
        } else if (sampleStats.altitude != null) {
            sampleStats.altitude
        } else if (routePtsAlts.isNotEmpty()) {
            com.example.analysis.AltitudeStats.reduce(routePtsAlts)
        } else {
            null
        }
        // Battery voltage extremes (owner pipeline task 3, 2026-09-16), reduced from the real 0142
        // samples exactly like the altitude window.
        val voltStats = sampleStats.voltage

        // Fuel level start, end, and delta % (mandatory per-trip fuel change tracking)
        val startFuelPercent = stats.firstLevel
        val endFuelPercent = stats.lastLevel
        val fuelDeltaPercent = if (startFuelPercent != null && endFuelPercent != null) {
            endFuelPercent - startFuelPercent
        } else null

        // The trip log files must carry the same altitude window as the database row, or a
        // backup -> reinstall -> import round trip silently strips elevation from every past trip.
        val metadataForFiles = metadata.copy(
            maxAltitudeM = altStats?.maxAltitudeM,
            minAltitudeM = altStats?.minAltitudeM,
            minVoltageV = voltStats?.minV,
            maxVoltageV = voltStats?.maxV,
            startFuelPercent = startFuelPercent,
            endFuelPercent = endFuelPercent,
            fuelDeltaPercent = fuelDeltaPercent,
            adapter = if (recovered) metadata.adapter + " (recovered after the app was killed)" else metadata.adapter
        ).apply { endTimeUtc = endStamp }

        val sessionDir = File(recordingsDir, "session_$sessionId").apply { mkdirs() }
        val txCsvFile = File(sessionDir, "${sessionId}_transactions.csv")
        val sampleCsvFile = File(sessionDir, "${sessionId}_samples.csv")
        val jsonFile = File(sessionDir, "$sessionId.json")

        // Before the trip's own files: once those exist, recovery treats the trip as saved and
        // discards the journal.
        val journalTyres = journal.tyreFile(sessionId)
        val tyreFile = if (journalTyres.length() > 0) {
            runCatching {
                File(sessionDir, journalTyres.name).also { dest ->
                    AtomicFiles.write(dest) { journalTyres.copyTo(it, overwrite = true) }
                }
            }.onFailure { android.util.Log.e("RecordingManager", "tyre file not saved for $sessionId", it) }.getOrNull()
        } else null

        runCatching { CsvExporter.exportTransactionsToCsv(txCsvFile, metadataForFiles, txList) }
            .onFailure { failed("readings file", it) }
        runCatching { CsvExporter.exportSynchronizedSamplesToCsv(sampleCsvFile, sampleList) }
            .onFailure { failed("samples file", it) }
        runCatching { JsonExporter.exportToJson(jsonFile, metadataForFiles, txList) }
            .onFailure { failed("JSON file", it) }

        // Copy the raw log into the session folder so the bundle is self-contained. The original
        // stays in files/raw_logs: findUnsavedRawLogs() filters by saved session id, so it will no
        // longer be offered for recovery, and keeping it costs nothing.
        val destRawLog = if (rawLogFile != null && rawLogFile.exists()) {
            runCatching {
                val dest = File(sessionDir, "${sessionId}_raw.txt")
                AtomicFiles.write(dest) { rawLogFile.copyTo(it, overwrite = true) }
                dest
            }.getOrNull()
        } else null

        val destRouteFile = File(sessionDir, "${sessionId}_route.csv")
        val gpxFile = File(sessionDir, "${sessionId}_route.gpx")
        val kmlFile = File(sessionDir, "${sessionId}_route.kml")
        val routeFiles = if (journalRoute.exists() && journalRoute.length() > 0) {
            val pts = GpxExporter.readRoutePointsFromCsv(journalRoute)
            if (pts.isNotEmpty()) {
                runCatching {
                    AtomicFiles.write(destRouteFile) { journalRoute.copyTo(it, overwrite = true) }
                    GpxExporter.saveGpxFile(gpxFile, metadataForFiles.sessionName, pts)
                    GpxExporter.saveKmlFile(kmlFile, metadataForFiles.sessionName, pts)
                    listOf(destRouteFile, gpxFile, kmlFile)
                }.getOrDefault(emptyList())
            } else emptyList()
        } else {
            // A repaired trip: its route was saved the first time.
            listOf(destRouteFile, gpxFile, kmlFile).filter { it.exists() }
        }

        val zipFile = File(sessionDir, "${sessionId}_bundle.zip")
        runCatching {
            val bundleFiles = listOfNotNull(txCsvFile, sampleCsvFile, jsonFile, destRawLog, tyreFile) + routeFiles
            ZipExporter.createTripZip(zipFile, bundleFiles)
        }.onFailure { android.util.Log.e("RecordingManager", "zip bundle failed", it) }

        persistTripToRoom(
            sessionId = sessionId,
            metadata = metadataForFiles,
            txList = txList,
            stats = stats,
            startTimestamp = startTimestamp,
            endTimestamp = endTimestamp,
            endStamp = endStamp,
            altStats = altStats,
            voltStats = voltStats
        )

        return SavedRecording(
            metadata = metadataForFiles,
            transactionCount = stats.rows,
            transactionCsvFile = txCsvFile,
            samplesCsvFile = sampleCsvFile,
            jsonFile = jsonFile,
            rawLogFile = destRawLog,
            zipFile = if (zipFile.exists()) zipFile else null,
            notWritten = notWritten
        )
    }

    /** Room reductions + rows. Shared so a recovered trip and a stopped trip are stored alike.
     *  Suspend because the Room DAOs are: a non-suspend wrapper would have to block a thread or
     *  fire-and-forget, and fire-and-forget is how a trip row goes missing while its files exist. */
    private suspend fun persistTripToRoom(
        sessionId: String,
        metadata: RecordingMetadata,
        txList: TripRows<TransactionRecord>,
        stats: TripStats,
        startTimestamp: Long,
        endTimestamp: Long,
        endStamp: String,
        altStats: com.example.analysis.AltitudeStats?,
        voltStats: com.example.analysis.VoltageExtremes?
    ) {
        val durationSec = maxOf(1L, (endTimestamp - startTimestamp) / 1000)

        val startFuelPercent = stats.firstLevel ?: metadata.startFuelPercent
        val endFuelPercent = stats.lastLevel ?: metadata.endFuelPercent
        val fuelDeltaPercent = if (startFuelPercent != null && endFuelPercent != null) {
            endFuelPercent - startFuelPercent
        } else metadata.fuelDeltaPercent

        runCatching {
            tripRepository.insertTrip(
                TripEntity(
                    id = sessionId,
                    title = metadata.sessionName,
                    vehicleName = metadata.vehicle,
                    adapterName = metadata.adapter,
                    protocolName = metadata.protocol,
                    startTimeUtc = metadata.startTimeUtc,
                    endTimeUtc = endStamp,
                    startTimestamp = startTimestamp,
                    endTimestamp = endTimestamp,
                    durationSeconds = durationSec,
                    status = "COMPLETED",
                    sampleCount = stats.rows,
                    rawLogCount = stats.rows,
                    maxRpm = stats.maxRpm ?: 0.0,
                    maxSpeedKmh = stats.maxSpeed ?: 0.0,
                    maxCoolantC = stats.maxCoolant ?: 0.0,
                    avgVoltageV = stats.avgVolt ?: 0.0,
                    detectedEcus = stats.detectedEcus,
                    healthScore = 100,
                    maxAltitudeM = altStats?.maxAltitudeM,
                    minAltitudeM = altStats?.minAltitudeM,
                    minVoltageV = voltStats?.minV,
                    maxVoltageV = voltStats?.maxV,
                    startFuelPercent = startFuelPercent,
                    endFuelPercent = endFuelPercent,
                    fuelDeltaPercent = fuelDeltaPercent
                )
            )
        }.onFailure { android.util.Log.e("RecordingManager", "trip insert failed for $sessionId", it) }

        runCatching { storeRows(sessionId, txList) }
            .onFailure { android.util.Log.e("RecordingManager", "sample insert failed for $sessionId", it) }

        // Event-driven refuel detection (owner 2026-09-19): the tank level PID's rise across a
        // stationary window - or across the session gap, engine off at the pump - is the event.
        // Runs at finalize so recovered sessions detect their refuels through the same rows.
        runCatching { detectRefuelEvents(stats) }
        // Car-pool orphan linking (owner 2026-09-19): rides logged by date and time while this
        // session was driving - including sessions that died abruptly and were recovered only
        // now - join the trip whose window covers them, the moment the trip exists.
        runCatching { relinkCarpoolEntries() }
            .onFailure { android.util.Log.e("RecordingManager", "carpool relink failed", it) }

        // Auto-run local AI Doctor analysis
        runCatching { tripRepository.runAiCarDoctorAnalysis(sessionId) }
            .onFailure { android.util.Log.e("RecordingManager", "AI doctor failed for $sessionId", it) }
    }

    /** Replaces the readings of a trip in the database, 500 at a time. */
    private suspend fun storeRows(sessionId: String, rows: TripRows<TransactionRecord>) {
        tripRepository.deleteSamplesForTrip(sessionId)
        rows.read { all ->
            all.mapIndexed { idx, tx -> sampleEntity(sessionId, idx, tx) }.chunked(500).forEach { tripRepository.insertSamples(it) }
        }
    }

    private fun sampleEntity(sessionId: String, idx: Int, tx: TransactionRecord) =
        TelemetrySampleEntity(
            tripId = sessionId,
            // Was `tx.timestampMonotonic`, which the live transport fills with
            // SystemClock.elapsedRealtime() - uptime, not an instant. This indexed
            // column is the trend chart's X axis and the fuel integrator's timeline, so
            // storing uptime made every axis label a 1970 clock time and made
            // cross-trip trends compare one phone's uptime against another's. The stamp
            // beside it states the real instant; store that. instantOf falls back to the
            // monotonic value only if the stamp cannot be read at all, which keeps the
            // column monotonic for ordering either way.
            timestamp = com.example.data.RecordTime.instantOf(
                tx.timestampMonotonic, tx.timestampUtc
            ) ?: tx.timestampMonotonic,
            timestampUtc = tx.timestampUtc,
            ecuCanId = tx.canRxId.ifBlank { "7E8" },
            pid = tx.pid,
            parameterName = tx.decodedParameter.ifBlank { "PID ${tx.pid}" },
            rawHex = tx.responseHex,
            numericValue = tx.decodedValue,
            displayValue = tx.decodedValueDisplay,
            unit = tx.unit,
            quality = "VALID",
            altitudeM = tx.altitudeM,
            sequence = idx.toLong()
        )

    /**
     * Reads a session's transactions/samples CSV from disk, recalculates all summary
     * metrics (distance, duration, average speed, max speed, max rpm, coolant, voltage,
     * fuel, start/end ODO, altitude), rebuilds the Room database rows for TripEntity and
     * TelemetrySampleEntity, and marks the trip status as COMPLETED.
     */
    suspend fun rebuildRoomTripFromDisk(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        val sessionDir = File(recordingsDir, "session_$sessionId")
        val txCsv = File(sessionDir, "${sessionId}_transactions.csv")
        val sampleCsv = File(sessionDir, "${sessionId}_samples.csv")
        val jsonFile = File(sessionDir, "$sessionId.json")
        val journalTx = journal.txFile(sessionId)
        val journalSample = journal.sampleFile(sessionId)

        val txList = TripRows.transactions(txCsv).takeIf { it.size > 0 } ?: TripRows.transactions(journalTx)
        val rawSampleList = TripRows.samples(sampleCsv).takeIf { it.size > 0 } ?: TripRows.samples(journalSample)
        val sampleList = if (txList.size > 0 && (rawSampleList.size == 0 || txList.size > rawSampleList.size * 2L)) {
            TripRows.replayed(txList).also { replayed ->
                runCatching { CsvExporter.exportSynchronizedSamplesToCsv(sampleCsv, replayed) }
            }
        } else {
            rawSampleList
        }
        val stats = TripStats().also { st -> txList.read { rows -> rows.forEach(st::add) } }
        val sampleStats = SampleStats().also { st -> sampleList.read { rows -> rows.forEach(st::add) } }

        if (stats.rows == 0 && sampleStats.rows == 0) {
            val rawFile = File(rawLogsDir, "raw_log_$sessionId.txt").takeIf { it.exists() }
                ?: File(sessionDir, "${sessionId}_raw.txt").takeIf { it.exists() }
            if (rawFile != null) {
                val outcome = recoverFromRawLog(rawFile)
                return@withContext outcome is RecoveryOutcome.Recovered
            }
            return@withContext false
        }

        val existingTrip = tripRepository.getTripById(sessionId)
        val metaFromJson = if (jsonFile.exists()) {
            runCatching { SessionJsonReader.readMetadata(jsonFile.reader()) }.getOrNull()
        } else null
        val metaFromJournal = if (journal.metaFile(sessionId).exists()) {
            journal.readMeta(sessionId)
        } else emptyMap()

        val sessionName = metaFromJson?.sessionName
            ?: existingTrip?.title
            ?: metaFromJournal["sessionName"]
            ?: "Kylaq Run $sessionId"
        val vehicleName = metaFromJson?.vehicle
            ?: existingTrip?.vehicleName
            ?: metaFromJournal["vehicle"]
            ?: "Škoda Kylaq 1.0 TSI (EA211)"
        val adapterName = metaFromJson?.adapter
            ?: existingTrip?.adapterName
            ?: metaFromJournal["adapter"]
            ?: "ELM327 Bluetooth"
        val protocolName = metaFromJson?.protocol
            ?: existingTrip?.protocolName
            ?: metaFromJournal["protocol"]
            ?: "ISO 15765-4 (CAN 11/500K)"
        val startStamp = metaFromJson?.startTimeUtc
            ?: existingTrip?.startTimeUtc
            ?: stats.firstStamp
            ?: sampleStats.firstStamp
            ?: RecordTime.stamp(System.currentTimeMillis())

        val startTimestamp = stats.startMs ?: sampleStats.startMs
            ?: existingTrip?.startTimestamp
            ?: RecordTime.parseMillis(startStamp)
            ?: System.currentTimeMillis()
        val endTimestamp = (if (stats.startMs != null) stats.endMs else sampleStats.endMs)
            ?: (startTimestamp + 1000L)
        val endStamp = RecordTime.stamp(endTimestamp)
        val durationSec = maxOf(1L, (endTimestamp - startTimestamp) / 1000)

        // Altitudes & Voltages
        val altStats = sampleStats.altitude
        val voltStats = sampleStats.voltage
        val maxRpm = stats.maxRpm ?: sampleStats.maxRpm ?: 0.0
        val maxSpeed = stats.maxSpeed ?: sampleStats.maxSpeed ?: 0.0
        val maxCoolant = stats.maxCoolant ?: sampleStats.maxCoolant ?: 0.0
        val avgVolt = sampleStats.avgVolt ?: stats.avgVolt ?: 0.0
        val detectedEcus = stats.detectedEcus
        val startFuelPercent = stats.firstLevel ?: existingTrip?.startFuelPercent
        val endFuelPercent = stats.lastLevel ?: existingTrip?.endFuelPercent
        val fuelDeltaPercent = if (startFuelPercent != null && endFuelPercent != null) {
            endFuelPercent - startFuelPercent
        } else existingTrip?.fuelDeltaPercent

        val totalCount = maxOf(stats.rows, sampleStats.rows)

        // Update Trip Entity
        tripRepository.insertTrip(
            TripEntity(
                id = sessionId,
                title = sessionName,
                vehicleName = vehicleName,
                adapterName = adapterName,
                protocolName = protocolName,
                startTimeUtc = startStamp,
                endTimeUtc = endStamp,
                startTimestamp = startTimestamp,
                endTimestamp = endTimestamp,
                durationSeconds = durationSec,
                status = "COMPLETED",
                sampleCount = totalCount,
                rawLogCount = totalCount,
                maxRpm = maxRpm,
                maxSpeedKmh = maxSpeed,
                maxCoolantC = maxCoolant,
                avgVoltageV = avgVolt,
                detectedEcus = detectedEcus,
                healthScore = 100,
                maxAltitudeM = altStats?.maxAltitudeM ?: existingTrip?.maxAltitudeM,
                minAltitudeM = altStats?.minAltitudeM ?: existingTrip?.minAltitudeM,
                minVoltageV = voltStats?.minV ?: existingTrip?.minVoltageV,
                maxVoltageV = voltStats?.maxV ?: existingTrip?.maxVoltageV,
                startFuelPercent = startFuelPercent,
                endFuelPercent = endFuelPercent,
                fuelDeltaPercent = fuelDeltaPercent
            )
        )

        // Insert Room samples
        if (stats.rows > 0) {
            storeRows(sessionId, txList)
        } else {
            tripRepository.deleteSamplesForTrip(sessionId)
            val entities = mutableListOf<TelemetrySampleEntity>()
            var seq = 0L
            sampleList.read { rows -> rows.forEach { smp ->
                val instant = com.example.data.RecordTime.parseMillis(smp.timestampUtc) ?: smp.timestampMonotonic
                fun addEntity(pid: String, param: String, value: Double?, unit: String) {
                    if (value != null) {
                        entities.add(
                            TelemetrySampleEntity(
                                tripId = sessionId,
                                timestamp = instant,
                                timestampUtc = smp.timestampUtc,
                                ecuCanId = "7E8",
                                pid = pid,
                                parameterName = param,
                                rawHex = "",
                                numericValue = value,
                                displayValue = String.format(java.util.Locale.US, "%.1f %s", value, unit),
                                unit = unit,
                                quality = "VALID",
                                altitudeM = smp.altitudeM,
                                sequence = seq++
                            )
                        )
                    }
                }
                addEntity("010C", "Engine Speed", smp.rpm, "rpm")
                addEntity("010D", "Vehicle Speed", smp.speedKmh, "km/h")
                addEntity("0104", "Engine Load", smp.engineLoadPct, "%")
                addEntity("0105", "Engine Coolant Temperature", smp.coolantC, "°C")
                addEntity("0142", "Control Module Voltage", smp.voltageV, "V")
                addEntity("019D", "Engine Fuel Rate (Mass)", smp.fuelRateGs, "g/s")
                addEntity("0162", "Actual Engine - Percent Torque", smp.engineTorquePct, "%")
                if (entities.size >= 500) { tripRepository.insertSamples(entities.toList()); entities.clear() }
            } }
            if (entities.isNotEmpty()) {
                tripRepository.insertSamples(entities)
            }
        }

        if (stats.rows > 0) {
            runCatching { detectRefuelEvents(stats) }
        }
        runCatching { relinkCarpoolEntries() }
        runCatching { tripRepository.runAiCarDoctorAnalysis(sessionId) }
        true
    }

    /**
     * Feeds a finalized session's decoded rows through [com.example.analysis.RefuelEventDetector]
     * and persists what it emits. The previous session's last level stamp supplies the gap event:
     * the owner's 09-17 fill rose 37.6 -> 93.7 % entirely between sessions, because auto-record
     * stops with the engine and the pump cut off at 12:05:06 with the key off.
     */
    private suspend fun detectRefuelEvents(stats: TripStats) = persistRefuelEvents(
        com.example.analysis.RefuelSessionScan.scan(stats.refuelRows), com.example.di.AppContainer.settingsRepository
    )

    /**
     * One-time backfill (owner 2026-09-19: "does the current logic detect the fuel refill
     * automatically?"): sessions finalized BEFORE the detector shipped were never scanned, so the
     * first launch on a build that has it replays every saved trip chronologically through the
     * same scanner - which is also how the 2026-09-17 fill (37.6 % at the end of one trip, 93.7 %
     * at the start of the next) becomes a visible event without re-driving anything. Idempotent:
     * event ids REPLACE, and the pref guard runs the pass exactly once.
     */
    suspend fun backfillRefuelEvents(force: Boolean = false) = withContext(Dispatchers.IO) {
        val settings = com.example.di.AppContainer.settingsRepository
        if (settings.refuelBackfillDone() && !force) return@withContext
        runCatching {
            for (trip in tripRepository.allTripsChronological()) {
                val rows = tripRepository.samplesForTripPids(
                    trip.id,
                    listOf(
                        com.example.analysis.RefuelEventDetector.PID_LEVEL,
                        com.example.analysis.RefuelEventDetector.PID_SPEED,
                        com.example.analysis.RefuelEventDetector.PID_ODO,
                        com.example.analysis.RefuelEventDetector.PID_RPM,
                        "2F", "0D", "A6", "0C"
                    )
                )
                if (rows.isEmpty()) continue
                persistRefuelEvents(
                    com.example.analysis.RefuelSessionScan.scan(
                        rows.map {
                            com.example.analysis.SinceRefuelStats.Row(
                                it.timestamp,
                                com.example.analysis.TripFuelSummary.normalizePidKey(it.pid),
                                it.numericValue
                            )
                        }
                    ),
                    settings
                )
            }
            settings.setRefuelBackfillDone()
        }.onFailure { android.util.Log.e("RecordingManager", "refuel backfill failed", it) }
    }

    private suspend fun persistRefuelEvents(
        scan: com.example.analysis.RefuelSessionScan.Result,
        settings: com.example.data.SettingsRepository
    ) {
        val capacity = settings.tankCapacityL()
        val events = scan.events.toMutableList()
        // Only a level from before this trip. A trip that goes on after a stop is scanned again as a whole.
        val before = settings.lastLevelStamp()
        before?.takeIf { it.first < (scan.firstLevel?.first ?: 0L) }?.let { stamp ->
            scan.firstLevel?.let { fl ->
                com.example.analysis.RefuelEventDetector.crossSession(
                    stamp.first, stamp.second, stamp.third, fl.first, fl.second, scan.firstOdo
                )?.let { events += it }
            }
        }
        scan.lastLevel?.takeIf { it.first >= (before?.first ?: 0L) }
            ?.let { settings.setLastLevelStamp(it.first, it.second, it.third) }
        for (ev in events) insertEventCarryCalibration(ev, capacity)
        // Owner 2026-09-23 full-up 38.54L: within-session rise (not between-sessions) must also
        // raise the receipt prompt on finalize. Previously only cross-session via maybeFlagRestartRefuel.
        runCatching {
            val newest = events.maxByOrNull { it.windowEndMs } ?: return@runCatching
            val now = System.currentTimeMillis()
            // Recent = within 7 days, not already calibrated, not dismissed.
            if (now - newest.windowEndMs > 7L * 24 * 60 * 60 * 1000) return@runCatching
            if (tripRepository.calibratedPumpFor(newest.windowEndMs) != null) return@runCatching
            if (settings.restartRefuelDismissedMs() == newest.windowEndMs) return@runCatching
            // Only raise if no prompt currently shown.
            if (_restartRefuel.value != null) return@runCatching
            _restartRefuel.value = RestartRefuel(
                idMs = newest.windowEndMs,
                tsStartMs = newest.windowStartMs,
                levelBeforePct = newest.levelBeforePct,
                levelAfterPct = newest.levelAfterPct,
                estLitres = newest.risePct / 100.0 * capacity,
                odoKm = newest.odoKm
            )
        }
    }

    private suspend fun relinkCarpoolEntries() {
        val carpool = com.example.di.AppContainer.carpoolRepository
        val orphans = carpool.entries().filter { it.tripId == null }
        if (orphans.isEmpty()) return
        val windows = tripRepository.allTripsChronological().map {
            com.example.data.CarpoolCodec.TripWindow(it.id, it.startTimestamp, it.endTimestamp)
        }
        orphans.forEach { o ->
            com.example.data.CarpoolCodec.whenMs(o)?.let { ms ->
                com.example.data.CarpoolCodec.tripLinkFor(ms, windows)?.let { link ->
                    carpool.save(o.copy(tripId = link))
                }
            }
        }
    }

    /**
     * One event to disk, REPLACE-idempotent by idMs (window end). The restart write and the
     * finalize write of the SAME between-sessions refuel share that id, so finalize upgrades the
     * row (with this session's own first odometer) instead of duplicating it - and a rewrite must
     * never drop pump litres a receipt already matched, so the calibration is carried across.
     */
    private suspend fun insertEventCarryCalibration(
        ev: com.example.analysis.RefuelEventDetector.Detected,
        capacity: Double
    ) {
        val existingPumpL =
            runCatching { tripRepository.calibratedPumpFor(ev.windowEndMs) }.getOrNull()
        tripRepository.insertRefuelEvent(
            com.example.data.db.entities.RefuelEventEntity(
                idMs = ev.windowEndMs,
                tsStartMs = ev.windowStartMs,
                tsEndMs = ev.windowEndMs,
                levelBeforePct = ev.levelBeforePct,
                levelAfterPct = ev.levelAfterPct,
                odoKm = ev.odoKm,
                // An ESTIMATE until a pump-litre calibration replaces it; labelled as such
                // in the UI, never presented as a measurement (no-fake-values rule).
                estLitres = ev.risePct / 100.0 * capacity,
                betweenSessions = if (ev.betweenSessions) 1 else 0,
                calibratedPumpL = existingPumpL,
                capacityL = capacity
            )
        )
    }

    /**
     * The "after" half of a between-sessions refuel, captured live: robust median 012F level of the
     * new session against the previous session's persisted stamp. Writes the event immediately -
     * the popup offers a receipt against an event that already exists in the ledger, and a
     * session that dies again still keeps the detection - then raises the prompt unless the owner
     * already answered it or a receipt already matched it.
     */
    private fun maybeFlagRestartRefuel(ts: Long, level: Double) {
        managerScope.launch {
            runCatching {
                val settings = com.example.di.AppContainer.settingsRepository
                val stamp = settings.lastLevelStamp() ?: return@runCatching
                val detected = com.example.analysis.RefuelEventDetector.crossSession(
                    stamp.first, stamp.second, stamp.third, ts, level, null
                ) ?: return@runCatching
                val capacity = settings.tankCapacityL()
                insertEventCarryCalibration(detected, capacity)
                val receipted = tripRepository.calibratedPumpFor(detected.windowEndMs) != null
                val answered = settings.restartRefuelDismissedMs() == detected.windowEndMs
                if (!receipted && !answered) {
                    _restartRefuel.value = RestartRefuel(
                        idMs = detected.windowEndMs,
                        tsStartMs = detected.windowStartMs,
                        levelBeforePct = detected.levelBeforePct,
                        levelAfterPct = detected.levelAfterPct,
                        estLitres = detected.risePct / 100.0 * capacity,
                        odoKm = detected.odoKm
                    )
                }
            }.onFailure { android.util.Log.e("RecordingManager", "restart refuel check failed", it) }
        }
    }

    // ── AUTOMATIC recovery of killed sessions (owner 2026-09-17) ───────────────────────
    //
    // Recovery used to be a banner on the Trips & Recordings screen that the owner had to notice
    // and tap. He did not, and a full day of driving stayed unrecovered. Recovery now runs BY
    // ITSELF on app start, rebuilds every cut-off session, and reports what it did.

    /** What the automatic pass did. Worded for the owner, not for a logcat. */
    data class RecoverySummary(
        val recoveredSessions: Int = 0,
        val recoveredTransactions: Int = 0,
        val sessionIds: List<String> = emptyList(),
        val lostSessions: List<String> = emptyList(),
        val failures: List<String> = emptyList()
    ) {
        val isClean: Boolean
            get() = recoveredSessions == 0 && lostSessions.isEmpty() && failures.isEmpty()

        fun notice(): String {
            val parts = mutableListOf<String>()
            if (recoveredSessions > 0) {
                parts += "Recovered $recoveredSessions killed session(s) - $recoveredTransactions " +
                    "OBD lines saved. They are in Trips & Recordings now; nothing to tap."
            }
            if (lostSessions.isNotEmpty()) {
                parts += "Could not recover ${lostSessions.size} session(s) " +
                    "(${lostSessions.joinToString()}) - no journal rows and no readable raw log."
            }
            if (failures.isNotEmpty()) parts += failures.joinToString(" | ")
            return parts.joinToString(" ")
        }
    }

    /**
     * Rebuilds every session the process died during. Safe to call repeatedly: a session is
     * removed from the pending set as soon as it is rebuilt, and one that cannot be rebuilt is
     * archived so it is reported once instead of forever.
     */
    suspend fun recoverUnfinishedSessions(skipFreshMs: Long = 0L): RecoverySummary? = withContext(Dispatchers.IO) {
        if (_recoveryRunning.value) return@withContext _journalRecovery.value
        _recoveryRunning.value = true
        val summary = try {
            // KILL-AUDIT FIX C2: the dedup below trusts _savedRecordings, whose first load is now
            // asynchronous (FIX C). Reload synchronously here - inside this IO context it is
            // cheap - so `savedIds` is complete before any journal is touched and a restart can
            // never rebuild a trip that already exists.
            loadSavedRecordings()
            var recovered = 0
            var transactions = 0
            val ids = mutableListOf<String>()
            val lost = mutableListOf<String>()
            val failures = mutableListOf<String>()
            val savedIds = _savedRecordings.value.map { it.metadata.sessionId }.toSet()
            // The session THIS process is recording right now has an unfinished journal by
            // definition - it only gets its `.finished` marker at STOP. Rebuilding it would write a
            // half trip and then fight the live recorder over the same files.
            val liveId = if (_isRecording.value) _currentSessionMetadata.value?.sessionId else null

            for (id in journal.unfinishedSessions()) {
                if (id == liveId) continue
                // This pass runs every minute: what failed is tried again at the next start or by hand.
                if (skipFreshMs > 0L && id in failedNow) continue
                // Resume window (owner 2026-09-21: the 31 km drive that came back as three
                // fragments): a journal cut off moments ago may belong to a drive that is
                // STILL running - the supervisors resume it into the same session instead
                // of letting recovery finalize one trip per process death. Past the window
                // the drive is genuinely over and recovery proceeds as always.
                if (skipFreshMs > 0L &&
                    SessionRecoveryPolicy.isResumable(
                        System.currentTimeMillis() - journal.txFile(id).lastModified(),
                        skipFreshMs
                    )
                ) continue
                // A saved trip that went on afterwards has more rows in the journal than in its file.
                if (id in savedIds && SessionJsonReader.countTransactionRows(journal.txFile(id)) <=
                    SessionJsonReader.countTransactionRows(File(recordingsDir, "session_$id/${id}_transactions.csv"))
                ) {
                    val rows = SessionJsonReader.countTransactionRows(File(recordingsDir, "session_$id/${id}_transactions.csv"))
                    val existingTrip = runCatching { tripRepository.getTripById(id) }.getOrNull()
                    if (existingTrip == null || existingTrip.status == "RECORDING" || tripRepository.sampleCountForTrip(id) < rows) {
                        rebuildRoomTripFromDisk(id)
                    }
                    if (missingParts(id, rows).isEmpty()) journal.discard(id)
                    continue
                }
                val rawLog = File(rawLogsDir, "raw_log_$id.txt").takeIf { it.exists() }
                val source = SessionRecoveryPolicy.chooseSource(
                    journalRowCount = SessionJsonReader.countTransactionRows(journal.txFile(id)),
                    rawLogBytes = rawLog?.length() ?: 0L
                )
                when (val r = if (source == SessionRecoveryPolicy.RecoverySource.JOURNAL) {
                    finalizeMutex.lock()
                    try { recoverJournalSession(id, rawLog) } finally { finalizeMutex.unlock() }
                } else {
                    RecoveryOutcome.NothingToRecover
                }) {
                    is RecoveryOutcome.Recovered -> {
                        recovered++; transactions += r.samples; ids += id
                        journal.discard(id)
                    }
                    // Its readings are still in the journal: try again at the next start.
                    is RecoveryOutcome.Failed -> { failures += "$id: ${r.reason}"; failedNow += id }
                    else -> {
                        // The journal is empty or unreadable. Fall back to the raw log, which is
                        // the older recovery path and still holds every frame that reached the phone.
                        val fromRaw = if (rawLog != null) {
                            runCatching { recoverFromRawLog(rawLog) }.getOrNull()
                        } else null
                        if (fromRaw is RecoveryOutcome.Recovered) {
                            recovered++; transactions += fromRaw.samples; ids += id
                            journal.discard(id)
                        } else if (fromRaw is RecoveryOutcome.Failed) {
                            failures += "$id: ${fromRaw.reason}"; failedNow += id
                        } else {
                            lost += id
                            // Archive it so the next launch does not offer the same corpse again.
                            if (rawLog != null) runCatching { archiveUnrecoverableRawLog(rawLog) }
                            journal.discard(id)
                        }
                    }
                }
            }

            // Raw logs with no journal at all: sessions recorded by an older build, or a drive
            // whose journal could not be opened. Still recoverable, still automatic.
            for (file in findUnsavedRawLogs()) {
                val id = com.example.analysis.RawLogRecovery.sessionIdOf(file.name) ?: continue
                if (id in savedIds || id in ids || id in lost || id == liveId) continue
                if (skipFreshMs > 0L && id in failedNow) continue
                // Same resume window as the journal loop: a raw log still being written (or
                // whose journal was cut off moments ago) belongs to a drive that may still
                // be running - recovering it now would finalize half a trip under the live
                // recorder's own session id.
                if (skipFreshMs > 0L &&
                    SessionRecoveryPolicy.isResumable(
                        System.currentTimeMillis() - file.lastModified(),
                        skipFreshMs
                    )
                ) continue
                when (val r = runCatching { recoverFromRawLog(file) }.getOrNull()) {
                    is RecoveryOutcome.Recovered -> {
                        recovered++; transactions += r.samples; ids += id
                    }
                    is RecoveryOutcome.Failed -> {
                        failures += "$id: ${r.reason}"; failedNow += id
                    }
                    else -> Unit // NothingToRecover: leave it, it may still be mid-drive.
                }
            }

            // Stored Room trips that got stuck in RECORDING state (e.g. process died or app was closed)
            val stuckTrips: List<TripEntity> = runCatching {
                tripRepository.getAllTrips().filter { it.status == "RECORDING" && it.id != liveId }
            }.getOrDefault(emptyList())
            for (stuck in stuckTrips) {
                if (stuck.id !in ids) {
                    val sessionDir = File(recordingsDir, "session_${stuck.id}")
                    val txFile = File(sessionDir, "${stuck.id}_transactions.csv")
                    val journalTx = journal.txFile(stuck.id)
                    val lastMod = when {
                        journalTx.exists() -> journalTx.lastModified()
                        txFile.exists() -> txFile.lastModified()
                        else -> stuck.startTimestamp
                    }
                    if (skipFreshMs > 0L && SessionRecoveryPolicy.isResumable(System.currentTimeMillis() - lastMod, skipFreshMs)) {
                        continue
                    }
                    val rebuilt = rebuildRoomTripFromDisk(stuck.id)
                    if (rebuilt) {
                        recovered++
                        ids += stuck.id
                    } else {
                        val endMs = stuck.endTimestamp ?: (stuck.startTimestamp + 1000L)
                        tripRepository.insertTrip(
                            stuck.copy(
                                status = "COMPLETED",
                                endTimestamp = endMs,
                                endTimeUtc = RecordTime.stamp(endMs)
                            )
                        )
                    }
                }
            }

            // Once per start of the app, and not while driving: a drive must not wait for old trips.
            if (!repairDone || skipFreshMs == 0L) {
                for (rec in _savedRecordings.value) {
                    if (_isRecording.value) break
                    val id = rec.metadata.sessionId
                    if (id in ids) continue
                    when (val r = repairCutTrip(rec)) {
                        is RecoveryOutcome.Recovered -> { recovered++; transactions += r.samples; ids += id }
                        is RecoveryOutcome.Failed -> failures += "$id: ${r.reason}"
                        else -> Unit
                    }
                }
                // Older versions put a raw log aside when its recovery failed, also for lack of memory.
                val checked = context.getSharedPreferences("trip_repair", Context.MODE_PRIVATE)
                for (file in File(rawLogsDir, "archived").listFiles().orEmpty()) {
                    if (_isRecording.value) break
                    val id = com.example.analysis.RawLogRecovery.sessionIdOf(file.name) ?: continue
                    if (id in savedIds || id in ids || checked.getLong("archived_$id", -1L) == file.length()) continue
                    val r = recoverFromRawLog(file)
                    if (r is RecoveryOutcome.Recovered) { recovered++; transactions += r.samples; ids += id }
                    else checked.edit().putLong("archived_$id", file.length()).apply()
                }
                repairDone = !_isRecording.value
            }

            if (recovered > 0) loadSavedRecordings()
            if (SessionRecoveryPolicy.shouldAnnounce(recovered, lost.size, failures.size)) {
                RecoverySummary(recovered, transactions, ids, lost, failures)
            } else {
                null
            }
        } catch (e: Exception) {
            android.util.Log.e("RecordingManager", "auto recovery failed", e)
            RecoverySummary(failures = listOf("auto-recovery error: ${e.message ?: e.javaClass.simpleName}"))
        }
        _recoveryRunning.value = false
        _journalRecovery.value = summary
        summary
    }

    /**
     * Rebuilds one cut-off session from its journal.
     *
     * The journal already holds the DECODED transactions - parameter name, value, unit, status,
     * per-line GPS altitude - so recovery reads them back instead of re-parsing raw hex and
     * re-decoding, which is what the raw-log path has to do. Rows are replayed through the same
     * pure [mergeSample] the live recorder used, so the wide sample rows are identical to the ones
     * STOP would have written.
     */
    internal suspend fun recoverJournalSession(
        sessionId: String,
        rawLogFile: File?,
        txFile: File = journal.txFile(sessionId),
        sampleFile: File = journal.sampleFile(sessionId),
        savedAs: RecordingMetadata? = null
    ): RecoveryOutcome {
        return try {
            // The journal's monotonic column is UPTIME (SystemClock.elapsedRealtime), not an
            // instant: re-anchor every row to its own IST stamp before anything downstream -
            // window, replayed wide rows, Room rows - reads a clock that says 1970.
            val wallTx = TripRows.transactions(txFile).map { tx ->
                val wall = SessionRecoveryPolicy.wallEpochMs(tx.timestampUtc, tx.timestampMonotonic)
                if (wall == tx.timestampMonotonic) tx else tx.copy(timestampMonotonic = wall)
            }
            if (wallTx.size == 0) return RecoveryOutcome.NothingToRecover

            val meta = journal.readMeta(sessionId)
            // The trip window is the DATA window: first frame to last frame. The journal also
            // records when the session was opened, but using that as the start would add the
            // connect-to-first-response gap to every recovered duration - and the raw-log recovery
            // path has always used the first telemetry line, so the two now agree.
            val startMs = wallTx.read { rows -> rows.minOf { it.timestampMonotonic } }
            val openedMs = meta["startEpochMillis"]?.toLongOrNull()
                ?: RecordTime.parseMillis(meta["startTime"])
                ?: startMs

            // Samples journal missing or short (an older build, a write failure): replay the wide
            // rows from the transactions so the trip still gets them. Same pure fold as live.
            val sampleRows = TripRows.samples(sampleFile)
            val samples = if (SessionRecoveryPolicy.samplesUsable(sampleRows.size, wallTx.size)) sampleRows
            else TripRows.replayed(wallTx)

            // Keep the name the drive was given when it started, but say it was recovered: the
            // owner looks for "Recovered Run" in the trip list to know a drive was rescued rather
            // than stopped, and losing that marker would make a killed trip indistinguishable from
            // a normal one.
            val recordedName = meta["sessionName"]?.takeIf { it.isNotBlank() }
            val name = when {
                recordedName == null -> "Recovered Run " + RecordTime.display(openedMs)
                recordedName.startsWith("Recovered") -> recordedName
                else -> "$recordedName (recovered)"
            }
            val metadata = savedAs?.copy(startTimeUtc = RecordTime.stamp(startMs)) ?: RecordingMetadata(
                sessionId = sessionId,
                sessionName = name,
                vehicle = meta["vehicle"]?.ifBlank { null } ?: "Škoda Kylaq 1.0 TSI (EA211)",
                vehicleId = meta["vehicleId"]?.ifBlank { null },
                profile = meta["profile"]?.ifBlank { null } ?: "India-Market 1.0 TSI",
                adapter = meta["adapter"]?.ifBlank { null } ?: "ELM327 v1.5 Bluetooth Classic",
                protocol = meta["protocol"]?.ifBlank { null } ?: "ISO 15765-4 CAN 11-bit 500kbps",
                canBitrate = meta["canBitrate"]?.ifBlank { null } ?: "500 kbps",
                startTimeUtc = RecordTime.stamp(startMs)
            )

            val saved = finalizeSession(
                metadata = metadata,
                txList = wallTx,
                sampleList = samples,
                rawLogFile = rawLogFile,
                recovered = savedAs == null,
                // The live altitude belongs to the drive that is running now.
                useLiveAltitude = false
            ) ?: return RecoveryOutcome.NothingToRecover

            val missing = saved.notWritten + missingParts(sessionId, saved.transactionCount)
            if (missing.isNotEmpty()) RecoveryOutcome.Failed("not saved completely (${missing.distinct().joinToString()})")
            else RecoveryOutcome.Recovered(sessionId, saved.transactionCount)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("RecordingManager", "journal recovery failed for $sessionId", e)
            RecoveryOutcome.Failed(e.message ?: e.javaClass.simpleName)
        }
    }


    /**
     * Brings back the end of a saved trip. Until 1.0.977 a long trip could be saved only in part (it did
     * not fit in memory), and the journal with the rest could be deleted. The rest is taken from the
     * journal, or from the raw log, which is never deleted. Without the rest it changes nothing.
     */
    internal suspend fun repairCutTrip(rec: SavedRecording): RecoveryOutcome {
        // The trip may be about to be saved, or it goes on right now.
        finalizeMutex.lock()
        return try {
            val id = rec.metadata.sessionId
            val savedEnd = CsvExporter.lastRowMillis(rec.transactionCsvFile)
            val journalTx = journal.txFile(id)
            val raw = File(rawLogsDir, "raw_log_$id.txt")
            when {
                savedEnd == null || _currentSessionMetadata.value?.sessionId == id -> RecoveryOutcome.NothingToRecover
                (CsvExporter.lastRowMillis(journalTx) ?: 0L) > savedEnd + CUT_MS ->
                    recoverJournalSession(id, raw.takeIf { it.exists() }, savedAs = rec.metadata)
                (com.example.analysis.RawLogRecovery.lastLineMillis(raw) ?: 0L) > savedEnd + CUT_MS ->
                    appendFromRawLog(rec, raw)
                else -> RecoveryOutcome.NothingToRecover
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("RecordingManager", "trip repair failed for ${rec.metadata.sessionId}", e)
            RecoveryOutcome.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            finalizeMutex.unlock()
        }
    }

    private suspend fun appendFromRawLog(rec: SavedRecording, raw: File): RecoveryOutcome {
        val id = rec.metadata.sessionId
        val checked = context.getSharedPreferences("trip_repair", Context.MODE_PRIVATE)
        if (checked.getLong(id, -1L) == raw.length()) return RecoveryOutcome.NothingToRecover
        val saved = TripRows.transactions(rec.transactionCsvFile)
        val savedSamples = TripRows.samples(rec.samplesCsvFile)
        // The latest time in the file: in some old trips the last rows are not the newest.
        val savedEnd = TripStats().also { st -> saved.read { rows -> rows.forEach(st::add) } }.endMs
            ?: return RecoveryOutcome.NothingToRecover
        val rest = TripRows.rawLog(raw, ::rowFromRawLog)
        val txFile = File(context.cacheDir, "repair_${id}_transactions.csv")
        val sampleFile = File(context.cacheDir, "repair_${id}_samples.csv")
        try {
            var added = 0
            txFile.bufferedWriter().use { out ->
                out.append(CsvExporter.TRANSACTIONS_HEADER).append("\n")
                saved.read { rows -> rows.forEach { out.append(CsvExporter.transactionRow(id, it)).append("\n") } }
                rest.read { rows ->
                    rows.filter { it.timestampMonotonic > savedEnd }
                        .forEach { out.append(CsvExporter.transactionRow(id, it)).append("\n"); added++ }
                }
            }
            if (added < 10) {
                checked.edit().putLong(id, raw.length()).apply()
                return RecoveryOutcome.NothingToRecover
            }
            // The saved samples carry the altitude, so they are kept and only the rest is replayed.
            if (savedSamples.size == saved.size) {
                sampleFile.bufferedWriter().use { out ->
                    out.append(CsvExporter.SAMPLES_HEADER).append("\n")
                    savedSamples.read { rows -> rows.forEach { out.append(CsvExporter.sampleRow(it)).append("\n") } }
                    TripRows.replayed(TripRows.transactions(txFile)).read { rows ->
                        rows.drop(saved.size).forEach { out.append(CsvExporter.sampleRow(it)).append("\n") }
                    }
                }
            }
            return recoverJournalSession(id, raw, txFile, sampleFile, rec.metadata)
        } finally {
            txFile.delete(); sampleFile.delete()
        }
    }

    fun loadSavedRecordings() {
        val result = mutableListOf<SavedRecording>()
        val dirs = recordingsDir.listFiles()?.filter { it.isDirectory && it.name.startsWith("session_") } ?: emptyList()

        for (dir in dirs) {
            val sessionId = dir.name.removePrefix("session_")
            val jsonFile = File(dir, "$sessionId.json")
            val txCsv = File(dir, "${sessionId}_transactions.csv")
            val sampleCsv = File(dir, "${sessionId}_samples.csv")
            val rawFile = File(dir, "${sessionId}_raw.txt")
            val zipFile = File(dir, "${sessionId}_bundle.zip")

            if (jsonFile.exists()) {
                try {
                    // STREAM, never materialise (owner crash log 2026-09-20: OOM at the
                    // 256 MB heap, thrown on the UI thread mid-recomposition). The old
                    // readText()+JSONObject built the ENTIRE drive - every journaled OBD
                    // row of every session - in RAM on each app start; once trips piled
                    // up that alone filled the heap and the next Compose allocation died.
                    // The metadata is streamed field by field, the transactions array is
                    // skipped, and the count comes from the CSV's data rows.
                    val meta = SessionJsonReader.readMetadata(jsonFile.reader())
                    if (meta != null) {
                        val parsedMs = RecordTime.parseMillis(meta.startTimeUtc)
                        val fixedMeta = if (parsedMs == null || parsedMs < RecordTime.MIN_PLAUSIBLE_EPOCH_MS) {
                            val nameMatch = Regex("""\b(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2})\b""").find(meta.sessionName)
                            val nameParsedMs = nameMatch?.value?.let { RecordTime.parseMillis(it) }
                            val fallbackMtime = nameParsedMs
                                ?: jsonFile.lastModified().takeIf { it in RecordTime.MIN_PLAUSIBLE_EPOCH_MS..RecordTime.MAX_PLAUSIBLE_EPOCH_MS }
                                ?: System.currentTimeMillis()
                            meta.copy(startTimeUtc = RecordTime.stamp(fallbackMtime))
                        } else {
                            meta
                        }
                        result.add(
                            SavedRecording(
                                metadata = fixedMeta,
                                transactionCount = SessionJsonReader.countTransactionRows(txCsv),
                                transactionCsvFile = txCsv,
                                samplesCsvFile = sampleCsv,
                                jsonFile = jsonFile,
                                rawLogFile = if (rawFile.exists()) rawFile else null,
                                zipFile = if (zipFile.exists()) zipFile else null
                            )
                        )
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        _savedRecordings.value = result.sortedByDescending { rec ->
            val startMs = com.example.data.RecordTime.parseMillis(rec.metadata.startTimeUtc)
            if (startMs != null && startMs in com.example.data.RecordTime.MIN_PLAUSIBLE_EPOCH_MS..com.example.data.RecordTime.MAX_PLAUSIBLE_EPOCH_MS) {
                startMs
            } else {
                rec.jsonFile.lastModified()
            }
        }
    }

    // ── Unsaved raw-log recovery (owner 2026-09-15) ────────────────────────────────
    // A recording lives in RAM until STOP finalizes it; a process kill mid-drive
    // (swipe-away / battery optimization / crash) loses the trip — but the raw log was
    // flushed to disk after every line, so the drive survives and can be rebuilt here.

    private val rawLogsDir: File get() = File(context.filesDir, "raw_logs")

    /** Raw-log sessions on disk that were never finalized into a saved trip, newest first. */
    fun findUnsavedRawLogs(): List<File> {
        val saved = _savedRecordings.value.map { it.metadata.sessionId }.toSet()
        val direct = rawLogsDir.listFiles()?.filter { f ->
            val id = com.example.analysis.RawLogRecovery.sessionIdOf(f.name)
            id != null && id !in saved && f.length() > 64L
        } ?: emptyList()
        return direct.sortedByDescending { it.lastModified() }
    }

    /**
     * WHY every recovery outcome is reported (owner 2026-09-16: "Still im unable to
     * recover the logs"): recoverFromRawLog used to return null silently and the
     * ViewModel swallowed it, so tapping Recover looked completely dead - including
     * when a half-finished earlier attempt left an EMPTY session dir that blocked all
     * later attempts forever.
     */
    sealed class RecoveryOutcome {
        data class Recovered(val sessionId: String, val samples: Int) : RecoveryOutcome()
        object NothingToRecover : RecoveryOutcome()
        object AlreadyRecovered : RecoveryOutcome()
        data class Failed(val reason: String) : RecoveryOutcome()
    }

    /**
     * Moves a raw log that carries no recoverable telemetry out of the scan dir (kept,
     * never deleted) so the recovery banner stops offering it forever.
     */
    fun archiveUnrecoverableRawLog(file: File) {
        try {
            val archiveDir = File(rawLogsDir, "archived").apply { mkdirs() }
            if (file.parentFile?.absolutePath != archiveDir.absolutePath) {
                file.renameTo(File(archiveDir, file.name))
            }
        } catch (_: Exception) {}
    }

    /**
     * Rebuilds and persists a killed recording from its raw log, producing the same
     * artifacts as stopRecording() (session dir, CSV/JSON/ZIP bundle, Room trip +
     * samples, AI analysis). Every outcome is reported - silence was the bug. GPS
     * altitude stays null for recovered trips — honest blank, never invented.
     */
    suspend fun recoverFromRawLog(file: File): RecoveryOutcome = withContext(Dispatchers.IO) {
        try {
            val sessionId = com.example.analysis.RawLogRecovery.sessionIdOf(file.name)
                ?: return@withContext RecoveryOutcome.Failed("unrecognised raw-log file name")
            val sessionDirCheck = File(recordingsDir, "session_$sessionId")
            if (sessionDirCheck.exists()) {
                // A crashed earlier attempt can leave an EMPTY stub dir that made every
                // later Recover tap return null forever. Complete session = already in
                // Trips; incomplete stub = delete it and recover properly this time.
                // Same criterion as loadSavedRecordings(): the session JSON is what makes
                // a session dir a real saved recording. CSV-only dirs are crashed stubs.
                val complete = File(sessionDirCheck, "$sessionId.json").exists()
                if (complete) return@withContext RecoveryOutcome.AlreadyRecovered
                sessionDirCheck.deleteRecursively()
            }

            val txList = TripRows.rawLog(file, ::rowFromRawLog)
            if (txList.size < 10) return@withContext RecoveryOutcome.NothingToRecover
            val startMs = txList.read { rows -> rows.first().timestampMonotonic }
            val endMs = txList.read { rows -> rows.last().timestampMonotonic }
            val metadata = RecordingMetadata(
                sessionId = sessionId,
                sessionName = "Recovered Run " + RecordTime.display(startMs),
                startTimeUtc = iso(startMs),
                adapter = "ELM327 Bluetooth (recovered from raw log)"
            )
            metadata.endTimeUtc = iso(endMs)

            // This path used to write an EMPTY samples CSV, so a trip recovered from its raw log
            // came back with a transactions file and no curves, no fuel trend and no X-ray wide
            // rows. Replay the same pure fold the live recorder uses and the recovered trip is
            // shaped exactly like a stopped one.
            val sampleList = TripRows.replayed(txList)

            // One finalization path for STOP, orphan save, journal recovery and raw-log recovery:
            // they had already drifted (this one skipped the altitude/voltage extremes and wrote no
            // sample rows), and drift between copies of the same job is how a trip ends up half
            // saved.
            val saved = finalizeSession(
                metadata = metadata,
                txList = txList,
                sampleList = sampleList,
                rawLogFile = file,
                recovered = true,
                useLiveAltitude = false
            )

            loadSavedRecordings()
            val missing = saved?.let { it.notWritten + missingParts(sessionId, it.transactionCount) }.orEmpty()
            if (missing.isNotEmpty()) RecoveryOutcome.Failed("not saved completely (${missing.distinct().joinToString()})")
            else RecoveryOutcome.Recovered(sessionId, txList.size)
        } catch (e: Exception) {
            e.printStackTrace()
            RecoveryOutcome.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun rowFromRawLog(t: com.example.analysis.RawLogRecovery.Telemetry): TransactionRecord {
        val pidDef = com.example.model.StandardPidCatalog.lookup(t.pidHex2)
        // decode() needs the payload WITH its "41 <pid>" header - handing it the
        // bare data bytes returns INVALID_RESPONSE (strict malformed-frame rule).
        val decoded = com.example.protocol.PidDecoder.decode(pidDef, t.decodeBytes)
        return TransactionRecord(
            timestampUtc = iso(t.epochMillis),
            timestampMonotonic = t.epochMillis,
            direction = Direction.RX,
            canRxId = t.canId,
            requestHex = "01${t.pidHex2}",
            responseHex = t.responseHex,
            service = "01",
            pid = pidDef.pid,
            rawPayload = t.payloadBytes.joinToString("") { "%02X".format(it) },
            decodedParameter = decoded.parameterName,
            decodedValue = decoded.numericValue,
            decodedValueDisplay = decoded.displayValue,
            unit = decoded.unit,
            responseStatus = ResponseStatus.OK
        )
    }

    /**
     * Manually creates a reconstructed trip record to fill an unlogged driving gap between sessions.
     */
    suspend fun createManualReconstructedTrip(
        title: String,
        startOdoKm: Double,
        endOdoKm: Double,
        startMs: Long,
        durationSeconds: Long,
        driveMode: String = "D",
        acState: String = "ON",
        fuelLiters: Double? = null,
        carpoolRiders: String = "",
        carpoolFare: Double = 0.0,
        notes: String = ""
    ): SavedRecording? = withContext(Dispatchers.IO) {
        val distKm = maxOf(0.1, endOdoKm - startOdoKm)
        val durSec = maxOf(60L, durationSeconds)
        val endMs = startMs + durSec * 1000L
        val startStampUtc = RecordTime.stamp(startMs)
        val endStampUtc = RecordTime.stamp(endMs)
        val sessionId = "manual_${System.currentTimeMillis()}"

        val calculatedFuelL = fuelLiters ?: (distKm / 10.5)
        val fuelRateLh = calculatedFuelL / (durSec / 3600.0)
        val fuelRateMassGps = fuelRateLh * 745.0 / 3600.0
        val avgSpeed = (distKm / (durSec / 3600.0)).coerceIn(1.0, 160.0)

        val metadata = RecordingMetadata(
            sessionId = sessionId,
            sessionName = title.ifBlank { "Manual Drive (Gap Filled)" },
            vehicle = "Škoda Kylaq 1.0 TSI (EA211)",
            adapter = "Manual Entry (Unlogged Gap Reconstructed)",
            protocol = "ISO 15765-4 (CAN 11/500K)",
            startTimeUtc = startStampUtc
        ).apply {
            endTimeUtc = endStampUtc
        }

        val stepCount = 8
        val dtMs = (durSec * 1000L) / stepCount
        val txList = mutableListOf<TransactionRecord>()
        val sampleList = mutableListOf<SynchronizedSample>()

        for (i in 0..stepCount) {
            val tMs = startMs + i * dtMs
            val tUtc = RecordTime.stamp(tMs)
            val frac = i.toDouble() / stepCount
            val curOdo = startOdoKm + frac * distKm
            val curSpeed = if (i == 0 || i == stepCount) 0.0 else avgSpeed * (0.9 + 0.2 * (i % 2))
            val curRpm = if (i == 0 || i == stepCount) 800.0 else 1800.0 + (i % 3) * 150.0

            txList.add(
                TransactionRecord(
                    timestampUtc = tUtc,
                    timestampMonotonic = tMs,
                    direction = Direction.RX,
                    canRxId = "7E8",
                    service = "01",
                    pid = "A6",
                    requestHex = "01A6",
                    decodedParameter = "Cluster Odometer",
                    decodedValue = curOdo,
                    unit = "km",
                    responseStatus = ResponseStatus.OK
                )
            )
            txList.add(
                TransactionRecord(
                    timestampUtc = tUtc,
                    timestampMonotonic = tMs,
                    direction = Direction.RX,
                    canRxId = "7E8",
                    service = "01",
                    pid = "0D",
                    requestHex = "010D",
                    decodedParameter = "Vehicle Speed",
                    decodedValue = curSpeed,
                    unit = "km/h",
                    responseStatus = ResponseStatus.OK
                )
            )
            txList.add(
                TransactionRecord(
                    timestampUtc = tUtc,
                    timestampMonotonic = tMs,
                    direction = Direction.RX,
                    canRxId = "7E8",
                    service = "01",
                    pid = "0C",
                    requestHex = "010C",
                    decodedParameter = "Engine RPM",
                    decodedValue = curRpm,
                    unit = "RPM",
                    responseStatus = ResponseStatus.OK
                )
            )
            txList.add(
                TransactionRecord(
                    timestampUtc = tUtc,
                    timestampMonotonic = tMs,
                    direction = Direction.RX,
                    canRxId = "7E8",
                    service = "01",
                    pid = "9D",
                    requestHex = "019D",
                    decodedParameter = "Engine Fuel Rate",
                    decodedValue = fuelRateMassGps,
                    unit = "g/s",
                    responseStatus = ResponseStatus.OK
                )
            )
            txList.add(
                TransactionRecord(
                    timestampUtc = tUtc,
                    timestampMonotonic = tMs,
                    direction = Direction.RX,
                    canRxId = "7E8",
                    service = "01",
                    pid = "42",
                    requestHex = "0142",
                    decodedParameter = "Control Module Voltage",
                    decodedValue = if (acState.equals("ON", ignoreCase = true)) 13.6 else 14.1,
                    unit = "V",
                    responseStatus = ResponseStatus.OK
                )
            )
            txList.add(
                TransactionRecord(
                    timestampUtc = tUtc,
                    timestampMonotonic = tMs,
                    direction = Direction.RX,
                    canRxId = "7E8",
                    service = "01",
                    pid = "05",
                    requestHex = "0105",
                    decodedParameter = "Engine Coolant Temperature",
                    decodedValue = 90.0,
                    unit = "°C",
                    responseStatus = ResponseStatus.OK
                )
            )

            sampleList.add(
                SynchronizedSample(
                    timestampUtc = tUtc,
                    timestampMonotonic = tMs,
                    rpm = curRpm,
                    speedKmh = curSpeed,
                    voltageV = if (acState.equals("ON", ignoreCase = true)) 13.6 else 14.1,
                    coolantC = 90.0,
                    fuelRateGs = fuelRateMassGps
                )
            )
        }

        val saved = finalizeSession(metadata, txList, sampleList, null, recovered = false)

        TripUserOverrideStore.save(
            context,
            TripUserOverride(
                tripId = sessionId,
                driveMode = driveMode,
                acState = acState,
                note = notes
            )
        )

        if (carpoolRiders.isNotBlank() || carpoolFare > 0.0) {
            val ridersList = carpoolRiders.split(",").map { it.trim() }.filter { it.isNotBlank() }
            val perRider = if (ridersList.isNotEmpty()) carpoolFare / ridersList.size else carpoolFare
            val carpoolRepo = CarpoolRepository(context)
            val entry = CarpoolCodec.CarpoolEntry(
                idMs = System.currentTimeMillis(),
                tripId = sessionId,
                dateUtc = endStampUtc,
                distanceKm = distKm,
                riders = if (ridersList.isNotEmpty()) {
                    ridersList.map { name -> CarpoolCodec.Rider(name = name, amount = perRider, distanceKm = distKm) }
                } else {
                    listOf(CarpoolCodec.Rider(name = "Rider", amount = carpoolFare, distanceKm = distKm))
                }
            )
            carpoolRepo.save(entry)
        }

        loadSavedRecordings()
        saved
    }

    /**
     * Every stamp this class writes goes through here.
     *
     * It used to be `isoUtc()`, formatting in UTC with a trailing `Z`. Owner mandate 2026-09-17:
     * "For all records use IST time only no UTC." The name stays `iso` because the shape is still
     * ISO-8601; the zone is now Asia/Kolkata and the offset is printed (`+05:30`), so a stamp can
     * never again be read as the wrong local time.
     */
    private fun iso(millis: Long): String = RecordTime.stamp(millis)

    fun renameRecording(sessionId: String, newName: String) {
        val sessionDir = File(recordingsDir, "session_$sessionId")
        val jsonFile = File(sessionDir, "$sessionId.json")
        if (jsonFile.exists()) {
            try {
                // Streamed rename (same 2026-09-20 OOM class): the old path read the whole
                // drive into a JSONObject and re-serialised it just to change one string.
                // Token-by-token copy with sessionName replaced; peak memory is one token.
                val tmp = File(sessionDir, "$sessionId.json.renaming")
                val renamed = jsonFile.reader().use { input ->
                    tmp.writer().use { output ->
                        SessionJsonReader.writeRenamedSession(input, output, newName)
                    }
                }
                if (renamed) {
                    if (!tmp.renameTo(jsonFile)) {
                        jsonFile.delete()
                        tmp.renameTo(jsonFile)
                    }
                } else {
                    // Not a JsonExporter document: leave the original untouched.
                    tmp.delete()
                }
                loadSavedRecordings()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun deleteRecording(sessionId: String) {
        val sessionDir = File(recordingsDir, "session_$sessionId")
        if (sessionDir.exists()) {
            sessionDir.deleteRecursively()
            loadSavedRecordings()
        }
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { tripRepository.deleteTrip(sessionId) }
                .onFailure { android.util.Log.e("RecordingManager", "trip delete failed", it) }
        }
    }

    /** Removes for good the trips that were deleted more than [DeletedTrips.KEEP_DAYS] days ago. */
    suspend fun removeExpiredTrips(nowMs: Long = System.currentTimeMillis()): Int = withContext(Dispatchers.IO) {
        val expired = tripRepository.expiredTripIds(nowMs)
        for (id in expired) {
            File(recordingsDir, "session_$id").deleteRecursively()
            tripRepository.deleteTrip(id)
        }
        if (expired.isNotEmpty()) loadSavedRecordings()
        expired.size
    }

    fun deleteAllRecordings() {
        recordingsDir.listFiles()?.forEach { file ->
            if (file.isDirectory) file.deleteRecursively() else file.delete()
        }
        loadSavedRecordings()
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { tripRepository.deleteAllTrips() }
                .onFailure { android.util.Log.e("RecordingManager", "delete-all failed", it) }
        }
    }

    /**
     * Merges multiple saved trips into one, sorted by wall time (owner 2026-09-21:
     * "there is no option make two trips to merge and make it one trip" — the
     * 31 km drive came back as 13 717 + 45 957 transactions plus a 3-tx stub,
     * each as its own trip; recovery saved them, but the UI had no way to stitch
     * them back into the single drive the cluster shows).
     *
     * The merged trip replays wide rows from the combined transactions so its
     * fuel, trends and altitude are computed from the same pure fold as live.
     * Readings that more than one trip holds are kept once ([MergedReadings]).
     * Original trips and raw files remain available as children of the merged trip. Returns the new SavedRecording or null when nothing to merge.
     */
    suspend fun mergeSessions(sessionIds: List<String>, newName: String? = null): SavedRecording? =
        withContext(Dispatchers.IO) {
            if (sessionIds.size < 2) return@withContext null
            // Deduplicate, keep order by start time later.
            val distinctIds = sessionIds.distinct()
            if (distinctIds.size < 2) return@withContext null

            val trips = mutableListOf<List<TransactionRecord>>()
            var firstMeta: RecordingMetadata? = null
            var earliestMs = Long.MAX_VALUE
            var latestMs = Long.MIN_VALUE
            var vehicleName = "Škoda Kylaq 1.0 TSI (EA211)"
            var vehicleId: String? = null
            var adapterName = "ELM327 v1.5 Bluetooth Classic"
            var protocolName = "ISO 15765-4 CAN 11-bit 500kbps"

            for (id in distinctIds) {
                val dir = File(recordingsDir, "session_$id")
                val txFile = File(dir, "${id}_transactions.csv")
                val loaded = if (txFile.exists()) {
                    CsvExporter.readTransactionsFromCsv(txFile, mustBeComplete = true)
                } else {
                    emptyList()
                }
                if (loaded.isEmpty() || tripRepository.getTripById(id)?.mergedIntoId != null || tripRepository.getTripById(id) == null) return@withContext null
                val wall = loaded.map { tx ->
                    val w = SessionRecoveryPolicy.wallEpochMs(tx.timestampUtc, tx.timestampMonotonic)
                    if (w == tx.timestampMonotonic) tx else tx.copy(timestampMonotonic = w)
                }
                trips += wall
                for (tx in wall) {
                    val ms = tx.timestampMonotonic
                    if (ms in RecordTime.MIN_PLAUSIBLE_EPOCH_MS..RecordTime.MAX_PLAUSIBLE_EPOCH_MS) {
                        if (ms < earliestMs) earliestMs = ms
                        if (ms > latestMs) latestMs = ms
                    }
                }
                if (firstMeta == null) {
                    val jsonFile = File(dir, "$id.json")
                    if (jsonFile.exists()) {
                        runCatching {
                            SessionJsonReader.readMetadata(jsonFile.reader())?.let { meta ->
                                firstMeta = meta
                                vehicleName = meta.vehicle
                                vehicleId = meta.vehicleId
                                adapterName = meta.adapter
                                protocolName = meta.protocol
                            }
                        }
                    }
                }
            }

            val sorted = MergedReadings.combine(trips).rows
            if (sorted.size < 2) return@withContext null
            if (earliestMs == Long.MAX_VALUE) {
                earliestMs = sorted.first().timestampMonotonic
                latestMs = sorted.last().timestampMonotonic
            }

            val newId = UUID.randomUUID().toString().take(8)
            val displayStart = RecordTime.display(earliestMs)
            val mergedName = newName?.takeIf { it.isNotBlank() }
                ?: "Merged Run $displayStart (${distinctIds.size} trips, ${sorted.size} tx)"

            val metadata = RecordingMetadata(
                sessionId = newId,
                sessionName = mergedName,
                vehicle = vehicleName,
                vehicleId = vehicleId,
                profile = "India-Market 1.0 TSI",
                adapter = "$adapterName (merged ${distinctIds.size} trips)",
                protocol = protocolName,
                canBitrate = "500 kbps",
                startTimeUtc = RecordTime.stamp(earliestMs)
            )

            val sampleList = SessionRecoveryPolicy.replaySamples(
                transactions = sorted,
                seed = SynchronizedSample(timestampUtc = "", timestampMonotonic = 0L),
                merge = { acc, tx -> mergeSample(acc, tx).copy(altitudeM = tx.altitudeM) }
            )

            val saved = try {
                val result = finalizeSession(
                    metadata = metadata,
                    txList = sorted,
                    sampleList = sampleList,
                    rawLogFile = null,
                    recovered = false,
                    useLiveAltitude = false
                ) ?: return@withContext null
                // finalizeSession logs a failed file or database write and goes on. The original
                // trips are hidden below, so the merged trip must be complete first.
                val missing = missingParts(newId, sorted.size)
                check(missing.isEmpty()) { "not saved completely (${missing.joinToString()}). The original trips are unchanged" }
                com.example.tyre.TyreTripLog.combine(
                    distinctIds.map { File(recordingsDir, "session_$it/$it${SessionJournal.TYRE_SUFFIX}") },
                    File(recordingsDir, "session_$newId/$newId${SessionJournal.TYRE_SUFFIX}")
                )
                tripRepository.linkMergedChildren(newId, distinctIds)
                result
            } catch (e: Throwable) {
                // Do not hide any leg and leave no half trip behind, also when the app is being
                // closed or memory ran out.
                withContext(kotlinx.coroutines.NonCancellable) {
                    File(recordingsDir, "session_$newId").deleteRecursively()
                    tripRepository.deleteTrip(newId)
                }
                throw e
            }

            loadSavedRecordings()
            saved
        }

    /** Parts of a saved trip that are absent or do not hold [rows] rows. Empty when the trip is complete. */
    internal suspend fun missingParts(sessionId: String, rows: Int): List<String> {
        val dir = File(recordingsDir, "session_$sessionId")
        return listOfNotNull(
            "readings file".takeIf { SessionJsonReader.countTransactionRows(File(dir, "${sessionId}_transactions.csv")) != rows },
            "samples file".takeIf { File(dir, "${sessionId}_samples.csv").length() == 0L },
            "JSON file".takeIf { File(dir, "$sessionId.json").length() == 0L },
            "database".takeIf {
                tripRepository.getTripById(sessionId) == null || tripRepository.sampleCountForTrip(sessionId) != rows
            }
        )
    }

    /**
     * Imports a single ZIP archive from a content URI.
     */
    suspend fun importZipFile(uri: android.net.Uri): ZipImportResult {
        val result = ZipImporter.importTripZip(context, uri, recordingsDir, tripRepository)
        if (result.success) {
            loadSavedRecordings()
            // A RESTORED trip is a recovered trip: car-pool rides logged standalone while it was
            // missing must re-check their time windows against it (owner's v2 acceptance: links
            // appear "when a recovered trip covers the ride"). finalizeSession does this for live
            // sessions; a Drive/ZIP restore must do exactly the same or the restore looks broken.
            runCatching { relinkCarpoolEntries() }
        }
        return result
    }

    /**
     * Imports multiple ZIP archives sequentially and returns a combined summary.
     */
    suspend fun importZipFiles(uris: List<android.net.Uri>): List<ZipImportResult> {
        val results = mutableListOf<ZipImportResult>()
        for (uri in uris) {
            val res = ZipImporter.importTripZip(context, uri, recordingsDir, tripRepository)
            results.add(res)
        }
        loadSavedRecordings()
        if (results.any { it.success }) runCatching { relinkCarpoolEntries() }
        return results
    }
}


