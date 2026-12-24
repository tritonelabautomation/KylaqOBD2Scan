package com.example.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.bluetooth.BluetoothDeviceInfo
import com.example.bluetooth.BluetoothManager
import com.example.bluetooth.ConnectionState
import com.example.bluetooth.ElmResponse
import com.example.data.db.entities.instantMs
import com.example.bluetooth.ElmTransport
import com.example.bluetooth.SimulationTransport
import kotlinx.coroutines.flow.firstOrNull
import com.example.analysis.DriveInsightsStore
import com.example.data.PollingSpeedMode
import com.example.data.RawLogEntry
import com.example.data.RawLogManager
import com.example.data.RecordingManager
import com.example.data.SavedRecording
import com.example.data.SettingsRepository
import com.example.model.BytePositionStats
import com.example.model.PidDefinition
import com.example.model.RecordingMetadata
import com.example.model.TransactionRecord
import com.example.protocol.PidDecoder
import com.example.protocol.SafetyValidator
import com.example.protocol.ValidationResult
import com.example.scheduler.ObdQuickConnect
import com.example.scheduler.ObdScheduler
import com.example.update.AppUpdateFeed
import com.example.update.AppUpdateInfo
import com.example.update.UpdateManager
import com.example.update.UpdateUiState
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

import com.example.di.AppContainer

class MainViewModel(application: Application) : AndroidViewModel(application) {
    init { AppContainer.init(application) }

    
    val rawLogManager = AppContainer.rawLogManager
    val gpsManager = AppContainer.gpsManager

    val gpsData = gpsManager.gpsData
    val settingsRepository = AppContainer.settingsRepository
    val recordingManager = AppContainer.recordingManager
    val bluetoothManager = AppContainer.bluetoothManager
    val obdScheduler = AppContainer.obdScheduler
    val fuelLogRepository = AppContainer.fuelLogRepository
    val carpoolRepository = AppContainer.carpoolRepository
    val maintenanceRepository = AppContainer.maintenanceRepository
    val expenseRepository = AppContainer.expenseRepository
    val documentRepository = AppContainer.documentRepository
    val reminderRepository = AppContainer.reminderRepository
    val tripPlanRepository = AppContainer.tripPlanRepository
    val cloudBackupManager = AppContainer.cloudBackupManager

    // Timer + guards must be BEFORE any init that touches them (NPE crash 2026-09-23 09:26 IST at line 350)
    private val _recordingDurationSeconds = MutableStateFlow(0L)
    val recordingDurationSeconds: StateFlow<Long> = _recordingDurationSeconds.asStateFlow()
    private var recordingTimerJob: Job? = null
    private var insightsPersistedForRecording = false
    @Volatile private var stopInitiatedHere = false

    // ── Background location (owner field report 2026-09-18: "Altitude") ────────────────────
    //
    // A 1 h 33 min recovered drive showed `-- m` altitude and an empty Altitude trend because
    // Android 10+ hands a foreground service NO location updates while the app is off-screen
    // unless ACCESS_BACKGROUND_LOCATION is granted. The phone spends a drive in a pocket, so
    // without it every sample is recorded with altitudeM = null. The decision of WHEN to offer the
    // permission lives in BackgroundLocationPolicy (tested); this ViewModel only observes grants and
    // publishes the state, so the Settings card and the altitude footnote read one truth.
    private val _bgLocationState =
        MutableStateFlow(com.example.service.BackgroundLocationPolicy.State.NEEDS_FOREGROUND)
    val backgroundLocationState: StateFlow<com.example.service.BackgroundLocationPolicy.State> =
        _bgLocationState.asStateFlow()

    /** Re-reads the grants. Called on resume and after any permission result. */
    fun refreshLocationPermissionState() {
        val fg = androidx.core.content.ContextCompat.checkSelfPermission(
            getApplication(), android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val bg = androidx.core.content.ContextCompat.checkSelfPermission(
            getApplication(), android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        _bgLocationState.value = com.example.service.BackgroundLocationPolicy.state(
            sdkInt = android.os.Build.VERSION.SDK_INT,
            foregroundGranted = fg,
            backgroundGranted = bg,
            lastDeclinedMs = settingsRepository.lastBgLocationDeclinedMs(),
            nowMs = System.currentTimeMillis()
        )
    }

    /** Recorded when a request comes back with foreground granted but background refused. */
    /** Detected refuel events, newest first (owner 2026-09-19 since-refuel tracking). */
    fun refuelEventsFlow() = recordingManager.tripRepository.refuelEventsFlow()

    /** The four PIDs every Driving-Data tab integrates: speed, two fuel rates, odometer. */
    private val summaryPids = listOf("010D", "019D", "015E", "01A6")

    /** Consumption since the newest detected refuel, from the app's own rows. Null if none yet. */
    suspend fun sinceRefuelStats(): com.example.analysis.SinceRefuelStats.Stats? {
        val repo = recordingManager.tripRepository
        val ev = repo.refuelEvents().firstOrNull() ?: return null
        val trips = repo.allTripsChronological().filter {
            it.status == "COMPLETED" && (it.endTimestamp ?: it.startTimestamp) >= ev.tsEndMs
        }
        if (trips.isEmpty()) {
            val rows = repo.samplesSince(ev.tsEndMs, summaryPids)
            return com.example.analysis.SinceRefuelStats.summarize(
                rows.map { com.example.analysis.SinceRefuelStats.Row(it.timestamp, it.pid, it.numericValue) }
            )
        }
        var totalDist = 0.0
        var totalFuel = 0.0
        var totalDuration = 0L
        for (t in trips) {
            val samples = repo.samplesForTripPids(t.id, summaryPids)
            if (samples.isNotEmpty()) {
                val stats = com.example.analysis.SinceRefuelStats.summarize(
                    samples.map { com.example.analysis.SinceRefuelStats.Row(it.timestamp, it.pid, it.numericValue) }
                )
                totalDist += stats.distanceKm
                totalFuel += stats.fuelLiters
                totalDuration += stats.durationSec
            }
        }
        val avgSpeed = if (totalDuration > 0) totalDist / (totalDuration / 3600.0) else null
        return com.example.analysis.SinceRefuelStats.Stats(totalDist, totalFuel, totalDuration, avgSpeed)
    }

    /**
     * Cluster LONG-TERM tab: everything the app has ever recorded, through the SAME integrator
     * as since-refuel - processed trip-by-trip to keep memory usage bounded (< 2 MB).
     */
    suspend fun longTermStats(): com.example.analysis.SinceRefuelStats.Stats? {
        val repo = recordingManager.tripRepository
        val allTrips = repo.allTripsChronological().filter { it.status == "COMPLETED" }
        if (allTrips.isEmpty()) return null
        var totalDist = 0.0
        var totalFuel = 0.0
        var totalDuration = 0L
        for (t in allTrips) {
            val samples = repo.samplesForTripPids(t.id, summaryPids)
            if (samples.isNotEmpty()) {
                val stats = com.example.analysis.SinceRefuelStats.summarize(
                    samples.map { com.example.analysis.SinceRefuelStats.Row(it.timestamp, it.pid, it.numericValue) }
                )
                totalDist += stats.distanceKm
                totalFuel += stats.fuelLiters
                totalDuration += stats.durationSec
            }
        }
        val avgSpeed = if (totalDuration > 0) totalDist / (totalDuration / 3600.0) else null
        return com.example.analysis.SinceRefuelStats.Stats(totalDist, totalFuel, totalDuration, avgSpeed)
    }

    /**
     * Cluster SINCE START tab: the live session while recording (rows straight from RAM), else
     * the last COMPLETED trip from its stored samples - the cluster resets at ignition, the app
     * keeps showing the finished drive until the next one starts.
     */
    suspend fun sinceStartStats(): com.example.analysis.SinceRefuelStats.Stats? {
        val repo = recordingManager.tripRepository
        val rows: List<com.example.analysis.SinceRefuelStats.Row> =
            if (recordingManager.isRecording.value) {
                recordingManager.currentTransactions.value.map { tx ->
                    com.example.analysis.SinceRefuelStats.Row(
                        com.example.data.RecordTime.instantOf(tx.timestampMonotonic, tx.timestampUtc)
                            ?: tx.timestampMonotonic,
                        tx.pid,
                        tx.decodedValue
                    )
                }
            } else {
                val trip = repo.allTripsChronological().lastOrNull { it.status == "COMPLETED" }
                    ?: return null
                repo.samplesForTripPids(trip.id, summaryPids).map {
                    com.example.analysis.SinceRefuelStats.Row(it.timestamp, it.pid, it.numericValue)
                }
            }
        if (rows.isEmpty()) return null
        return com.example.analysis.SinceRefuelStats.summarize(rows)
    }

    /** Current odometer, PID 01A6: newest row of the live session, else newest stored row. */
    suspend fun currentOdoKm(): Double? = currentPidValue("01A6")

    /** Current tank level, PID 012F: newest live row, else the previous session's last stamp. */
    suspend fun currentLevelPct(): Double? =
        currentPidValue("012F")
            ?: com.example.di.AppContainer.settingsRepository.lastLevelStamp()?.second
            ?: recordingManager.tripRepository.refuelEvents().maxByOrNull { it.tsEndMs }?.levelAfterPct

    suspend fun lastRecordedLevelPct(): Double? =
        com.example.di.AppContainer.settingsRepository.lastLevelStamp()?.second
            ?: recordingManager.tripRepository.refuelEvents().maxByOrNull { it.tsEndMs }?.levelBeforePct
            ?: currentLevelPct()

    private suspend fun currentPidValue(pid: String): Double? =
        if (recordingManager.isRecording.value) {
            val normPid = com.example.analysis.TripFuelSummary.normalizePidKey(pid)
            recordingManager.currentTransactions.value
                .lastOrNull { com.example.analysis.TripFuelSummary.normalizePidKey(it.pid) == normPid && it.decodedValue != null }?.decodedValue
        } else {
            recordingManager.tripRepository.latestNumericFor(pid)
        }

    /** Calibrated tank capacity for the range estimate (Settings holds it, prefs-backed). */
    fun tankCapacityL(): Double = com.example.di.AppContainer.settingsRepository.tankCapacityL()

    private val _overfillAuditItems =
        MutableStateFlow<List<com.example.analysis.AutoCutOverfillAuditor.FillAuditItem>>(emptyList())
    val overfillAuditItems: StateFlow<List<com.example.analysis.AutoCutOverfillAuditor.FillAuditItem>> =
        _overfillAuditItems

    private val dismissedOverfillPromptIds = java.util.Collections.synchronizedSet(mutableSetOf<Long>())

    private val _pendingOverfillPrompt =
        MutableStateFlow<com.example.analysis.AutoCutOverfillAuditor.FillAuditItem?>(null)
    val pendingOverfillPrompt: StateFlow<com.example.analysis.AutoCutOverfillAuditor.FillAuditItem?> =
        _pendingOverfillPrompt

    /**
     * Audits all past and recent fill-ups for > auto-cutoff overfills and re-derives the active
     * clean tank capacity strictly from non-overfilled fills.
     */
    fun refreshOverfillAuditAndTankCapacity() {
        viewModelScope.launch(Dispatchers.IO) {
            runOverfillAuditSync()
        }
    }

    private suspend fun runOverfillAuditSync() {
        val ctx = getApplication<Application>()
        val logs = fuelLogRepository.entries()
        val bunks = com.example.data.BunkNozzleStore.getAll(ctx)
        val events = runCatching { recordingManager.tripRepository.refuelEvents() }.getOrDefault(emptyList())
        val audited = com.example.analysis.AutoCutOverfillAuditor.auditAll(logs, bunks, events)
        _overfillAuditItems.value = audited
        _pendingOverfillPrompt.value = audited.firstOrNull {
            it.needsUserConfirmation && it.idMs !in dismissedOverfillPromptIds
        }
        val cleanCap = com.example.analysis.AutoCutOverfillAuditor.recomputeCleanTankCapacityL(
            fuelEntries = logs,
            bunkRecords = bunks,
            refuelEvents = events
        )
        com.example.di.AppContainer.settingsRepository.setTankCapacityL(cleanCap)
    }

    /**
     * Records the owner's Yes/No answer on whether the attendant filled even after auto-cutoff
     * (`true` = Overfilled after auto-cutoff, `false` = Stopped at auto-cutoff, `null` = Clear),
     * syncing both [FuelLogRepository] and [com.example.data.BunkNozzleStore] and re-deriving tank capacity.
     */
    fun setFillOverfillStatus(itemIdMs: Long, overfilled: Boolean?) {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val existingAudit = _overfillAuditItems.value.firstOrNull {
                it.idMs == itemIdMs || it.fuelEntryIdMs == itemIdMs || it.bunkRecordIdMs == itemIdMs
            }
            val fuelId = existingAudit?.fuelEntryIdMs ?: itemIdMs
            val bunkId = existingAudit?.bunkRecordIdMs ?: itemIdMs
            val entry = fuelLogRepository.entries().firstOrNull { it.idMs == fuelId }

            fuelLogRepository.setOverfilledAfterAutoCut(fuelId, overfilled)
            com.example.data.BunkNozzleStore.setOverfilledAfterAutoCut(
                context = ctx,
                idMs = bunkId,
                odometerKm = existingAudit?.odometerKm ?: entry?.odometerKm,
                pumpLitres = existingAudit?.pumpLitres ?: entry?.liters,
                overfilled = overfilled
            )
            if (overfilled != null) {
                dismissedOverfillPromptIds.remove(itemIdMs)
            }
            runOverfillAuditSync()
            triggerImmediateBackup()
        }
    }

    fun dismissOverfillPromptForNow(itemIdMs: Long) {
        dismissedOverfillPromptIds.add(itemIdMs)
        _pendingOverfillPrompt.value = _overfillAuditItems.value.firstOrNull {
            it.needsUserConfirmation && it.idMs !in dismissedOverfillPromptIds
        }
    }

    /**
     * Closes the brim-to-brim loop: a fuel-log entry whose odometer matches an uncalibrated refuel
     * event supplies the pump's litres, then clean tank capacity is re-derived excluding overfills.
     */
    fun calibrateAfterFuelEntry(litres: Double, odoKm: Double?, partial: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (!partial && litres > 0.0) {
                val repo = recordingManager.tripRepository
                val match = repo.refuelEvents().firstOrNull {
                    it.calibratedPumpL == null && (
                        (odoKm != null && it.odoKm != null && kotlin.math.abs(it.odoKm - odoKm) <= 15.0) ||
                        (System.currentTimeMillis() - it.tsEndMs <= 48 * 3600 * 1000L)
                    )
                }
                if (match != null) {
                    repo.calibrateRefuelEvent(match.idMs, litres)
                }
            }
            runOverfillAuditSync()
        }
    }

    /** Reconciles all uncalibrated refuel events against logged fuel receipts and audits overfills. */
    fun reconcileRefuelEventsWithFuelLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            val repo = recordingManager.tripRepository
            val events = repo.refuelEvents().filter { it.calibratedPumpL == null }
            if (events.isNotEmpty()) {
                val logs = fuelLogRepository.entries().filter { !it.partial && it.liters > 0.0 }
                for (ev in events) {
                    val match = logs.firstOrNull { log ->
                        (ev.odoKm != null && log.odometerKm != null && kotlin.math.abs(ev.odoKm - log.odometerKm) <= 15.0) ||
                        (kotlin.math.abs(ev.tsEndMs - log.idMs) <= 48 * 3600 * 1000L)
                    } ?: continue
                    repo.calibrateRefuelEvent(ev.idMs, match.liters)
                }
            }
            runOverfillAuditSync()
        }
    }

    /** Restart-refuel prompt from the recorder: first level row after start vs the last stamp. */
    val restartRefuel = recordingManager.restartRefuel

    /** Prefill for the Fuel & Costs receipt dialog when the owner answers the prompt. */
    data class ReceiptPrefill(
        val liters: Double,
        val odoKm: Double?,
        val whenMs: Long,
        val levelBeforePct: Double? = null,
        val levelAfterPct: Double? = null
    )

    private val _receiptPrefill = MutableStateFlow<ReceiptPrefill?> (null)
    val receiptPrefill: StateFlow<ReceiptPrefill?> = _receiptPrefill

    fun consumeReceiptPrefill() { _receiptPrefill.value = null }

    /**
     * Both answers end the prompt for THIS event (one popup per refuel, never a nag on every
     * restart): "Add Receipt" carries the estimate, the odometer and the restart instant into the
     * entry dialog; "Not Now" leaves the estimate in the ledger, where a receipt entered later
     * still matches it by odometer.
     */
    fun answerRestartRefuel(addReceipt: Boolean) {
        val c = recordingManager.restartRefuel.value ?: return
        if (addReceipt) _receiptPrefill.value = ReceiptPrefill(
            liters = c.estLitres,
            odoKm = c.odoKm,
            whenMs = c.idMs,
            levelBeforePct = c.levelBeforePct,
            levelAfterPct = c.levelAfterPct
        )
        recordingManager.clearRestartRefuel()
        viewModelScope.launch {
            com.example.di.AppContainer.settingsRepository.setRestartRefuelDismissedMs(c.idMs)
        }
    }

    /**
     * I/M readiness report (owner gap analysis 2026-09-19): what an inspection scan tool reads.
     * 0141 = this drive cycle, 0101 = since codes cleared; both on-demand through the live link,
     * never polled, so a car that answers slowly costs nothing while driving.
     */
    data class ReadinessReport(
        val cycle: com.example.analysis.ReadinessMonitors.Status?,
        val sinceCleared: com.example.analysis.ReadinessMonitors.Status?,
        val error: String? = null
    )

    private val _readinessReport = MutableStateFlow<ReadinessReport?>(null)
    val readinessReport: StateFlow<ReadinessReport?> = _readinessReport

    fun fetchReadiness() {
        val transport = activeTransport ?: return
        if (!transport.isConnected) return
        viewModelScope.launch {
            val r41 = transport.sendCommand("0141", 3000L)
            val r01 = transport.sendCommand("0101", 3000L)
            val cycle = r41.lines.firstOrNull()
                ?.let { com.example.analysis.ReadinessMonitors.fromResponseLine(it, "41") }
            val since = r01.lines.firstOrNull()
                ?.let { com.example.analysis.ReadinessMonitors.fromResponseLine(it, "01") }
            _readinessReport.value = ReadinessReport(
                cycle = cycle,
                sinceCleared = since,
                error = if (cycle == null && since == null) {
                    "No readable monitor frame from the ECU (NO DATA or unsupported) - not a " +
                        "fault verdict, just no answer to show."
                } else null
            )
        }
    }

    /**
     * Pump cost of one trip: its integrated fuel litres x the latest logged price per litre.
     * Null when the trip has no integratable rate rows or no price exists yet - the car-pool
     * maths then shows earned without a fabricated cost (no-fake-values rule).
     */
    suspend fun tripFuelCost(tripId: String): Double? {
        val price = fuelLogRepository.entries().maxByOrNull { it.idMs }?.pricePerL ?: return null
        if (price <= 0.0) return null
        val rows = recordingManager.tripRepository.samplesForTripPids(tripId, listOf("019D", "015E"))
        if (rows.isEmpty()) return null
        val s = com.example.analysis.TripFuelSummary.summarize(
            rows.map {
                com.example.analysis.TripFuelSummary.SamplePoint(it.pid, it.timestamp, it.numericValue)
            }
        )
        return if (s.fuelLiters > 0.01) s.fuelLiters * price else null
    }

    fun carpoolEntries(): List<com.example.data.CarpoolCodec.CarpoolEntry> =
        carpoolRepository.entries()

    fun deleteCarpool(idMs: Long) {
        carpoolRepository.delete(idMs)
        triggerImmediateBackup()
    }

    fun triggerImmediateBackup() {
        viewModelScope.launch {
            try {
                settingsRepository.driveTreeUri()?.let { tree ->
                    com.example.backup.DriveBackupClient.sendBackup(
                        getApplication(), android.net.Uri.parse(tree), recordingManager
                    )
                    settingsRepository.setLastBackupTimestamp(System.currentTimeMillis())
                }
            } catch (_: Exception) {}
            try {
                if (settingsRepository.googleAccountEmail.value != null) {
                    cloudBackupManager.performBackupNow()
                }
            } catch (_: Exception) {}
        }
    }

    fun addExpense(e: com.example.data.ExpenseCodec.ExpenseEntry) {
        expenseRepository.add(e)
        triggerImmediateBackup()
    }
    fun deleteExpense(idMs: Long) {
        expenseRepository.delete(idMs)
        triggerImmediateBackup()
    }
    fun addDocument(d: com.example.data.DocumentCodec.VehicleDocument) {
        documentRepository.add(d)
        triggerImmediateBackup()
    }
    fun deleteDocument(idMs: Long) {
        documentRepository.delete(idMs)
        triggerImmediateBackup()
    }
    fun addReminder(r: com.example.data.ReminderCodec.CustomReminder) {
        reminderRepository.add(r)
        triggerImmediateBackup()
    }
    fun deleteReminder(idMs: Long) {
        reminderRepository.delete(idMs)
        triggerImmediateBackup()
    }
    fun logMaintenance(l: com.example.data.MaintenanceCatalog.ServiceLog) {
        maintenanceRepository.log(l)
        triggerImmediateBackup()
    }
    fun setMaintenanceOdo(km: Double) {
        maintenanceRepository.setCurrentOdometerKm(km)
        triggerImmediateBackup()
    }

    /**
     * Saves the Service Inspection tab of `FillMissingTripDialog`.
     *
     * Every ticked task becomes one maintenance ledger line - the same record the health board
     * already reads - so a workshop bill logged here immediately changes the due state, the
     * ledger export and the cost history. It deliberately does NOT create a trip: a service
     * visit is not a drive, and a synthesised 0 km drive would corrupt economy and cost/km.
     *
     * The odometer is only advanced when the owner actually typed it, matching
     * [setMaintenanceOdo]; a blank field must not overwrite a known reading with zero.
     */
    fun logServiceInspection(request: com.example.ui.components.ServiceInspectionRequest) {
        if (request.entries.isEmpty()) return
        var saved = 0
        request.entries.forEach { entry ->
            if (entry.itemId.isBlank()) return@forEach
            maintenanceRepository.log(
                com.example.data.MaintenanceCatalog.ServiceLog(
                    itemId = entry.itemId,
                    // RecordTime is the one sanctioned clock: IST with an explicit offset.
                    dateUtc = com.example.data.RecordTime.stamp(entry.dateMs),
                    dateMs = entry.dateMs,
                    odometerKm = entry.odometerKm,
                    cost = entry.invoiceCostRupees,
                    rating = null,
                    notes = entry.toServiceNotes(),
                    billUri = entry.invoicePdfUri
                )
            )
            saved++
        }
        if (saved == 0) return
        request.odometerKm?.let { maintenanceRepository.setCurrentOdometerKm(it) }
        _mergeNotice.value = if (saved == 1) {
            "Service inspection logged" + request.totalInvoiceCostRupees.let {
                if (it > 0.0) String.format(java.util.Locale.US, " (₹%.2f)", it) else ""
            }
        } else {
            "$saved service tasks logged"
        }
        triggerImmediateBackup()
    }

    suspend fun tripTitleMap(): Map<String, String> =
        recordingManager.tripRepository.allTripsChronological().associate { it.id to it.title }

    fun updateTripAltitudeIfMissing(tripId: String, maxAlt: Double?, minAlt: Double?) {
        if (maxAlt == null && minAlt == null) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                recordingManager.tripRepository.updateTripAltitude(tripId, maxAlt, minAlt)
            } catch (e: Exception) {
                android.util.Log.w("MainViewModel", "failed to update altitude for trip $tripId", e)
            }
        }
    }

    /**
     * Save a car-pool ride, auto-linking it to whichever saved trip's time window covers the
     * ride's own date and time (owner 2026-09-19: "based on date & time input in car pool logging
     * trip can fetch at exact time if any car pool exist it can link to trip"). An explicit
     * tripId (saved from a trip's own card) always wins.
     */
    suspend fun saveCarpool(e: com.example.data.CarpoolCodec.CarpoolEntry) {
        val linked = e.tripId ?: com.example.data.CarpoolCodec.whenMs(e)?.let { ms ->
            com.example.data.CarpoolCodec.tripLinkFor(
                ms,
                recordingManager.tripRepository.allTripsChronological().map {
                    com.example.data.CarpoolCodec.TripWindow(it.id, it.startTimestamp, it.endTimestamp)
                }
            )
        }
        carpoolRepository.save(e.copy(tripId = linked))
        triggerImmediateBackup()
    }

    /**
     * Car-pool monthly roll-up (owner 2026-09-19): earned vs effective cost per IST month.
     * Pump costs are resolved BEFORE the pure grouping: the codec's cost lambda is deliberately
     * non-suspend so the month math stays JVM-testable without a coroutine harness.
     */
    suspend fun monthlyCarpool(): List<com.example.data.CarpoolCodec.MonthRow> {
        val entries = carpoolRepository.entries()
        val costs = entries.associate { e -> e.idMs to (e.tripId?.let { tripFuelCost(it) }) }
        val rows = com.example.data.CarpoolCodec.monthly(entries) { e -> costs[e.idMs] }
        // Cash-basis fuel: what the fuel ledger says he spent at the pump each IST month.
        val refuelByMonth = fuelLogRepository.entries()
            .groupBy { com.example.data.RecordTime.format("yyyy-MM", it.idMs) }
            .mapValues { (_, monthEntries) -> monthEntries.sumOf { it.totalCost } }
        return com.example.data.CarpoolCodec.withRefuelFuel(rows, refuelByMonth)
    }

    /**
     * Aggregates trips into IST day groups and monthly summaries with fuel spend,
     * car pool earnings, net effective prices and ₹/km (owner request 2026-09-30).
     */
    suspend fun loadDayWiseAggregation(): com.example.analysis.DailyTripCostAggregator.AggregationResult = withContext(Dispatchers.Default) {
        val hiddenIds = recordingManager.tripRepository.hiddenTripIds()
        val saved = savedRecordings.value.filter { it.metadata.sessionId !in hiddenIds }
        val carpools = carpoolRepository.entries()
        val fuelLogs = fuelLogRepository.entries()
        val latestPrice = fuelLogs.maxByOrNull { it.idMs }?.pricePerL ?: com.example.analysis.DailyTripCostAggregator.DEFAULT_FUEL_PRICE_INR
        val repo = recordingManager.tripRepository

        val tripIds = saved.map { it.metadata.sessionId }
        val keyPids = listOf("019D", "9D", "015E", "5E", "010D", "0D", "01A6", "A6", "012F", "2F")

        val tripInputs = saved.map { rec ->
            val sId = rec.metadata.sessionId
            val sRows = try {
                repo.samplesForTripPids(sId, keyPids)
            } catch (_: Exception) {
                emptyList()
            }
            val sPoints = if (sRows.isNotEmpty()) {
                val points = sRows.map { com.example.analysis.TripFuelSummary.SamplePoint(it.pid, it.timestamp, it.numericValue) }
                if (points.any { it.pid.equals("A6", true) || it.pid.equals("01A6", true) }) points
                else points + com.example.data.CsvExporter.readOdometerEndpoints(rec.transactionCsvFile)
            } else {
                samplePointsFromRecordingDisk(rec)
            }
            val summary = if (sPoints.isNotEmpty()) {
                com.example.analysis.TripFuelSummary.summarize(sPoints)
            } else null

            val startMs = com.example.data.RecordTime.parseMillis(rec.metadata.startTimeUtc)
                ?: rec.jsonFile.lastModified()

            com.example.analysis.DailyTripCostAggregator.TripRecordInput(
                tripId = rec.metadata.sessionId,
                sessionName = rec.metadata.sessionName,
                startTimeUtc = rec.metadata.startTimeUtc,
                startTimestampMs = startMs,
                durationSeconds = summary?.durationSeconds ?: 0L,
                distanceKm = summary?.distanceKm ?: 0.0,
                fuelLiters = summary?.fuelLiters ?: 0.0,
                kmPerLiter = summary?.kmPerLiter,
                startFuelPercent = rec.metadata.startFuelPercent ?: summary?.startFuelPercent,
                endFuelPercent = rec.metadata.endFuelPercent ?: summary?.endFuelPercent,
                fuelDeltaPercent = rec.metadata.fuelDeltaPercent ?: summary?.fuelDeltaPercent,
                isRefuelBrimEvent = summary?.isRefuelBrimEvent ?: false,
                transactionCount = rec.transactionCount,
                startOdometerKm = summary?.startOdometerKm,
                endOdometerKm = summary?.endOdometerKm
            )
        }

        val ctx = getApplication<Application>()
        val userOverrides = tripIds.associateWith { com.example.data.TripUserOverrideStore.get(ctx, it) }
        val bunkRecords = com.example.data.BunkNozzleStore.getAll(ctx)

        com.example.analysis.DailyTripCostAggregator.aggregate(
            trips = tripInputs,
            carpoolEntries = carpools,
            fuelLogs = fuelLogs,
            fuelPricePerL = latestPrice,
            nowMs = System.currentTimeMillis(),
            userOverrides = userOverrides,
            bunkRecords = bunkRecords
        )
    }

    data class HistoryAuditResult(
        val findings: Map<String, com.example.analysis.TripHistoryAudit.Finding>,
        val trips: Map<String, com.example.analysis.TripHistoryAudit.Trip>,
        val missingEndpoints: Int,
        val unreadableSources: Int
    )

    /** Read only endpoints, not entire recordings. Findings are published after the full scan:
     * an older overlapping or merged recording may change the result for a newer pair. */
    suspend fun auditTripHistory(
        onProgress: suspend (Int, Int) -> Unit = { _, _ -> }
    ): HistoryAuditResult = withContext(Dispatchers.IO) {
        val repo = recordingManager.tripRepository
        val hidden = repo.hiddenTripIds()
        val recordings = savedRecordings.value.filter { it.metadata.sessionId !in hidden }.sortedByDescending {
            com.example.data.RecordTime.parseMillis(it.metadata.startTimeUtc) ?: it.jsonFile.lastModified()
        }
        val rows = mutableListOf<com.example.analysis.TripHistoryAudit.Trip>()
        var unreadable = 0
        var missing = 0
        for ((index, rec) in recordings.withIndex()) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val endpoints = try { loadOdometerPoints(rec) } catch (e: java.io.IOException) {
                unreadable++
                emptyList()
            }
            if (endpoints.isEmpty()) missing++
            val start = com.example.data.RecordTime.parseMillis(rec.metadata.startTimeUtc) ?: rec.jsonFile.lastModified()
            val end = com.example.data.RecordTime.parseMillis(rec.metadata.endTimeUtc)
                ?: endpoints.lastOrNull()?.timestampMs?.takeIf { it >= start }
            rows.add(com.example.analysis.TripHistoryAudit.Trip(rec.metadata.sessionId, rec.metadata.sessionName, start, end,
                endpoints.firstOrNull()?.value, endpoints.lastOrNull()?.value))
            if (index == 0 || (index + 1) % 5 == 0 || index + 1 == recordings.size) {
                withContext(Dispatchers.Main) { onProgress(index + 1, recordings.size) }
            }
        }
        HistoryAuditResult(com.example.analysis.TripHistoryAudit.audit(rows), rows.associateBy { it.id }, missing, unreadable)
    }

    /** Compares a separate trip with its merged trip, reading by reading. Changes nothing. */
    suspend fun checkMergedLeg(parentId: String, childId: String): com.example.data.MergedLegVerifier.Result = withContext(Dispatchers.IO) {
        fun dir(id: String) = File(recordingManager.recordingsDir, "session_$id")
        fun only(suffix: String) = File(dir(childId), "$childId$suffix").length() > 0 && !(File(dir(parentId), "$parentId$suffix").length() > 0)
        val altitude = File(dir(childId), "${childId}_samples.csv").let { f ->
            f.isFile && runCatching { f.useLines { l -> l.drop(1).any { it.substringAfterLast(',').isNotBlank() } } }.getOrDefault(true)
        }
        val override = com.example.data.TripUserOverrideStore.get(getApplication(), childId)
        val extras = listOfNotNull(
            "GPS route".takeIf { only("_route.csv") },
            "raw adapter log".takeIf { only("_raw.txt") },
            "altitude per reading".takeIf { altitude },
            "your notes and trip choices".takeIf { override != com.example.data.TripUserOverride(childId) }
        )
        com.example.data.MergedLegVerifier.verify(
            File(dir(childId), "${childId}_transactions.csv"), File(dir(parentId), "${parentId}_transactions.csv"), extras
        )
    }

    suspend fun archiveMergedLeg(parentId: String, childId: String) {
        recordingManager.tripRepository.archivePossibleMergedLeg(parentId, childId)
    }

    suspend fun restoreArchivedLeg(parentId: String, childId: String) {
        recordingManager.tripRepository.restoreArchivedLeg(parentId, childId)
    }

    /**
     * Extracts telemetry sample points directly from disk CSV/journal for a session.
     * Used when Room database contains 0 rows for a trip so distance/fuel/duration are never 0.0.
     */
    fun samplePointsFromDisk(sessionId: String): List<com.example.analysis.TripFuelSummary.SamplePoint> {
        val sessionDir = File(recordingManager.recordingsDir, "session_$sessionId")
        val sampleCsv = File(sessionDir, "${sessionId}_samples.csv")
        val txCsv = File(sessionDir, "${sessionId}_transactions.csv")
        val journalTx = recordingManager.journal.txFile(sessionId)
        val journalSample = recordingManager.journal.sampleFile(sessionId)

        val sFile = if (sampleCsv.exists() && sampleCsv.length() > 0) sampleCsv else if (journalSample.exists() && journalSample.length() > 0) journalSample else null
        if (sFile != null && sFile.length() > 0) {
            val points = mutableListOf<com.example.analysis.TripFuelSummary.SamplePoint>()
            runCatching {
                com.example.data.CsvExporter.readSamplesFromCsv(sFile).forEach { s ->
                    val t = com.example.data.RecordTime.parseMillis(s.timestampUtc) ?: s.timestampMonotonic
                    s.speedKmh?.let { points.add(com.example.analysis.TripFuelSummary.SamplePoint("010D", t, it)) }
                    s.fuelRateLh?.let { points.add(com.example.analysis.TripFuelSummary.SamplePoint("015E", t, it)) }
                    s.rpm?.let { points.add(com.example.analysis.TripFuelSummary.SamplePoint("010C", t, it)) }
                    s.voltageV?.let { points.add(com.example.analysis.TripFuelSummary.SamplePoint("0142", t, it)) }
                    s.coolantC?.let { points.add(com.example.analysis.TripFuelSummary.SamplePoint("0105", t, it)) }
                    s.engineTorquePct?.let { points.add(com.example.analysis.TripFuelSummary.SamplePoint("0162", t, it)) }
                }
            }
            if (points.isNotEmpty()) {
                val tx = if (txCsv.exists() && txCsv.length() > 0) txCsv else journalTx
                points.addAll(com.example.data.CsvExporter.readOdometerEndpoints(tx))
                return points
            }
        }

        val tFile = if (txCsv.exists() && txCsv.length() > 0) txCsv else if (journalTx.exists() && journalTx.length() > 0) journalTx else null
        if (tFile != null && tFile.length() > 0) {
            return com.example.data.CsvExporter.readSamplePointsFromCsv(tFile)
        }

        return emptyList()
    }

    suspend fun loadOdometerPoints(rec: SavedRecording): List<com.example.analysis.TripFuelSummary.SamplePoint> {
        val rows = recordingManager.tripRepository.odometerEndpoints(rec.metadata.sessionId)
        if (rows.isNotEmpty()) return rows.map { com.example.analysis.TripFuelSummary.SamplePoint(it.pid, it.timestamp, it.numericValue) }
        // Same disk choice as the trip-card fallback when no Room samples exist.
        val tx = rec.transactionCsvFile.takeIf { it.exists() && it.length() > 0 }
            ?: recordingManager.journal.txFile(rec.metadata.sessionId)
        return com.example.data.CsvExporter.readOdometerEndpoints(tx)
    }

    fun samplePointsFromRecordingDisk(rec: SavedRecording): List<com.example.analysis.TripFuelSummary.SamplePoint> {
        return samplePointsFromDisk(rec.metadata.sessionId)
    }

    /**
     * Loads samples for a trip from Room database, falling back to disk CSV/journal and
     * backfilling Room asynchronously if Room is empty.
     */
    suspend fun loadSamplesForTripWithFallback(tripId: String): List<com.example.data.db.entities.TelemetrySampleEntity> = withContext(Dispatchers.IO) {
        val trip = recordingManager.tripRepository.getTripById(tripId)
        val roomSamples = recordingManager.tripRepository.getSamplesForTrip(tripId)
        val expectedCount = maxOf(trip?.sampleCount ?: 0, trip?.rawLogCount ?: 0)

        // If Room samples are empty or truncated (< 25% of expected transactions when > 1000 txs)
        if (roomSamples.isEmpty() || (expectedCount > 1000 && roomSamples.size < expectedCount / 4)) {
            recordingManager.rebuildRoomTripFromDisk(tripId)
            val refreshed = recordingManager.tripRepository.getSamplesForTrip(tripId)
            if (refreshed.isNotEmpty()) return@withContext refreshed
        }

        if (roomSamples.isNotEmpty()) {
            return@withContext roomSamples
        }

        val diskPoints = samplePointsFromDisk(tripId)
        diskPoints.mapIndexed { idx, pt ->
            com.example.data.db.entities.TelemetrySampleEntity(
                tripId = tripId,
                timestamp = pt.timestampMs,
                timestampUtc = com.example.data.RecordTime.stamp(pt.timestampMs),
                ecuCanId = "7E8",
                pid = pt.pid,
                parameterName = "PID ${pt.pid}",
                rawHex = "",
                numericValue = pt.value,
                displayValue = "",
                unit = "",
                sequence = idx.toLong()
            )
        }
    }

    /**
     * One-tap recalculate & re-parse action: re-reads disk CSV transactions, recalculates all
     * metrics (distance, duration, fuel, speed, RPM, coolant, voltage, altitude), rebuilds
     * Room database rows, and refreshes the saved recordings state.
     */
    suspend fun recalculateTripMetrics(tripId: String): Boolean = withContext(Dispatchers.IO) {
        val success = recordingManager.rebuildRoomTripFromDisk(tripId)
        recordingManager.loadSavedRecordings()
        success
    }

    private val _fuelTagChangeTick = MutableStateFlow(0L)
    val fuelTagChangeTick: StateFlow<Long> = _fuelTagChangeTick.asStateFlow()

    fun setTripFuelTag(tripId: String, station: String, grade: String, additive: String?, dosageMl: Double?) {
        val ctx = getApplication<Application>()
        val current = com.example.data.TripUserOverrideStore.get(ctx, tripId)
        val brand = com.example.analysis.FuelBrandTagger.detectBrand(station)
        val updated = current.copy(
            fuelBrand = brand.displayName,
            fuelStation = station,
            fuelGrade = grade,
            fuelAdditive = additive
        )
        com.example.data.TripUserOverrideStore.save(ctx, updated)
        _fuelTagChangeTick.value += 1
        viewModelScope.launch {
            recordingManager.loadSavedRecordings()
            triggerImmediateBackup()
        }
    }

    fun noteBackgroundLocationDeclined() {
        settingsRepository.setLastBgLocationDeclinedMs(System.currentTimeMillis())
        refreshLocationPermissionState()
    }

    init {
        refreshLocationPermissionState()
    }

    init {
        viewModelScope.launch {
            var wasRecording = false
            recordingManager.isRecording.collect { recording ->
                if (recording && !wasRecording) {
                    _recordingDurationSeconds.value = 0L
                    recordingTimerJob?.cancel()
                    recordingTimerJob = viewModelScope.launch {
                        while (recordingManager.isRecording.value) {
                            delay(1000)
                            _recordingDurationSeconds.value++
                        }
                    }
                }
                if (wasRecording && !recording && !stopInitiatedHere) {
                    stopInitiatedHere = true
                    recordingTimerJob?.cancel()
                    gpsManager.stopTracking()
                    if (!insightsPersistedForRecording) {
                        insightsPersistedForRecording = true
                        persistDriveInsights()
                    }
                    try {
                        settingsRepository.driveTreeUri()?.let { tree ->
                            com.example.backup.DriveBackupClient.sendBackup(
                                getApplication(), android.net.Uri.parse(tree), recordingManager
                            )
                            settingsRepository.setLastBackupTimestamp(System.currentTimeMillis())
                        }
                    } catch (_: Exception) {}
                    try {
                        if (settingsRepository.googleAccountEmail.value != null) {
                            AppContainer.cloudBackupManager.performBackupNow()
                        } else {
                            AppContainer.cloudBackupManager.performAutoBackupIfNeeded()
                        }
                    } catch (_: Exception) {}
                    refreshUnsavedRawLogs()
                }
                wasRecording = recording
            }
        }

        // Elevation logging for the ride X-ray: GPS altitude when available, silent otherwise.
        obdScheduler.altitudeSource = {
            val g = gpsManager.gpsData.value
            if (g.isAvailable) g.altitudeMeters else null
        }
        // Rebuild anything a killed process left behind, before the owner has to ask.
        runAutoRecovery()
    }
    val catalogRepository = AppContainer.catalogRepository

    var activeTransport: ElmTransport? = null
        private set

    val connectionState: StateFlow<ConnectionState> = bluetoothManager.connectionState
    val connectedDeviceName: StateFlow<String?> = bluetoothManager.connectedDeviceName
    val connectionStatusMessage: StateFlow<String> = bluetoothManager.statusMessage

    /** Human-readable notes from the auto-connect/auto-record supervisors. */
    private val _automationMessage = MutableStateFlow<String?>(null)
    val automationMessage: StateFlow<String?> = _automationMessage.asStateFlow()

    val isPolling: StateFlow<Boolean> = obdScheduler.isPolling

    private val _selectedCanProtocol = MutableStateFlow(com.example.model.KylaqProtocolProfile.DEFAULT_CAN_PROTOCOL)
    val selectedCanProtocol: StateFlow<com.example.model.CanProtocol> = _selectedCanProtocol.asStateFlow()

    val protocolHealth: StateFlow<com.example.model.ProtocolHealth> = AppContainer.protocolHealth.asStateFlow()
    
    private val _protocolVerificationResult = MutableStateFlow<com.example.model.ProtocolVerificationResult?>(null)
    val protocolVerificationResult: StateFlow<com.example.model.ProtocolVerificationResult?> = _protocolVerificationResult.asStateFlow()

    data class AdapterHardwareClassification(
        val rawFirmware: String?,
        val isStn: Boolean = false,
        val isClone: Boolean = false,
        val label: String = "Adapter Connected",
        val description: String = ""
    )

    private val _adapterHardwareClassification = MutableStateFlow<AdapterHardwareClassification?>(null)
    val adapterHardwareClassification: StateFlow<AdapterHardwareClassification?> = _adapterHardwareClassification.asStateFlow()

    private val _adapterVoltage = MutableStateFlow<String?>(null)
    val adapterVoltage: StateFlow<String?> = _adapterVoltage.asStateFlow()

    private val _adapterFirmware = MutableStateFlow<String?>(null)
    val adapterFirmware: StateFlow<String?> = _adapterFirmware.asStateFlow()

    private val _vehicleVin = MutableStateFlow<String?>(settingsRepository.savedVin.value)
    val vehicleVin: StateFlow<String?> = _vehicleVin.asStateFlow()
    
    private val _vinDecodeResult = MutableStateFlow<com.example.protocol.VinDecodeResult?>(null)
    val vinDecodeResult: StateFlow<com.example.protocol.VinDecodeResult?> = _vinDecodeResult.asStateFlow()

    private var lastVinAttemptMs = 0L

    init {
        settingsRepository.savedVin.value?.let { saved ->
            if (saved.isNotBlank()) {
                viewModelScope.launch {
                    _vinDecodeResult.value = com.example.protocol.VinDecoder.decodeVin(saved, catalogRepository)
                }
            }
        }
    }

    init {
        // Auto-seed default Škoda Kylaq profile so "My Garage" is ready on first launch
        viewModelScope.launch {
            val vehicles = recordingManager.tripRepository.allVehiclesFlow.firstOrNull() ?: emptyList()
            if (vehicles.isEmpty()) {
                val vin = settingsRepository.savedVin.value?.takeIf { it.isNotBlank() && it != "VIN Unavailable" } ?: "MEXKPEPC2TG028855"
                recordingManager.tripRepository.insertVehicle(
                    com.example.data.db.entities.VehicleEntity(
                        id = "kylaq-default",
                        make = "Škoda",
                        model = "Kylaq",
                        year = "2025",
                        vin = vin,
                        defaultProtocol = "ISO 15765-4 (CAN 11/500)",
                        nickname = "Kylaq 1.0 TSI AT",
                        catalogEngineId = "1.0 TSI EA211 (85 kW / 115 PS)",
                        catalogTransmissionId = "6-speed Torque Converter (AQ250)",
                        notes = "Signature+ / AT (EA211 1.0 TSI)"
                    )
                )
            }
        }
    }

    init {
        // Replay trips finalized before the refuel detector shipped, once, on first launch
        // (owner 2026-09-19: "does the current logic detect the fuel refill automatically?").
        viewModelScope.launch { 
            recordingManager.backfillRefuelEvents()
            reconcileRefuelEventsWithFuelLogs()
        }
    }

    init {
        // The VIN resolves itself (owner 2026-09-19: "VIN is not resolved yet"). The auto-connect
        // path never opens the scan screen - the only place that used to ask the ECU for 0902 - so
        // a drive connected in the background could show "VIN Unavailable" forever with no button
        // press coming. Ask once the link is up AND frame evidence says the bus is talking;
        // throttled to one attempt per minute so a flapping verdict cannot spam mode-09 reads.
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(connectionState, com.example.di.AppContainer.protocolHealth) { c, h -> c to h }
                .collect { (c, h) ->
                    val vin = _vehicleVin.value
                    val needsVin = vin.isNullOrBlank() || vin == "VIN Unavailable"
                    val linkUp = c == ConnectionState.CONNECTED &&
                        (h == com.example.model.ProtocolHealth.WORKING ||
                            h == com.example.model.ProtocolHealth.PARTIAL)
                    if (needsVin && linkUp && System.currentTimeMillis() - lastVinAttemptMs > 60_000L) {
                        lastVinAttemptMs = System.currentTimeMillis()
                        kotlinx.coroutines.delay(1200)
                        fetchVehicleVin()
                    }
                }
        }
    }

    fun fetchVehicleVin() {
        val transport = activeTransport ?: return
        if (!transport.isConnected) return

        viewModelScope.launch {
            // Set header to 7E0 for Mode 09 query so Engine ECU 7E8 responds with VIN
            transport.sendCommand("ATSH 7E0", 1000L)
            val resp = transport.sendCommand("0902", 3000L)

            if (resp.status != com.example.model.ResponseStatus.OK || resp.lines.isEmpty()) {
                val fallback = settingsRepository.savedVin.value
                if (!fallback.isNullOrBlank()) {
                    _vehicleVin.value = fallback
                    _vinDecodeResult.value = com.example.protocol.VinDecoder.decodeVin(fallback, catalogRepository)
                } else {
                    _vehicleVin.value = "VIN Unavailable"
                    _vinDecodeResult.value = null
                }
                return@launch
            }

            try {
                // Mode 09 PID 02 response structure (SAE J1979):
                // Byte 0 = 0x49 (Mode 09 + 0x40)
                // Byte 1 = 0x02 (PID for VIN)
                // Byte 2 = 0x01 (VIN record indicator)
                // Bytes 3-19 = exactly 17 ASCII VIN characters
                //
                // Total payload: exactly 20 bytes.
                //
                // Response may arrive as ISO-TP multi-frame:
                // 7E8 10 14 49 02 01 ...
                // 7E8 21 ...
                // 7E8 22 ...
                //
                // ISO-TP ensures frames from different CAN IDs are kept separate.
                // VIN ECU Authority Model: Only 7E8 (Engine) and 7E1 (Transmission)
                // are authoritative for VIN. Other ECUs cannot provide VIN.

                val allMessages = com.example.protocol.IsoTpParser.reassembleLines(resp.lines)

                // Collect all valid VIN candidates with their source ECU
                val candidates = com.example.protocol.VinAuthority.collectVinCandidates(allMessages)

                // Apply VIN ECU authority policy
                val result = com.example.protocol.VinAuthority.selectVinByAuthority(candidates)

                when (result) {
                    is com.example.protocol.VinSelectionResult.Success -> {
                        _vehicleVin.value = result.vin
                        settingsRepository.setSavedVin(result.vin)
                        _vinDecodeResult.value = com.example.protocol.VinDecoder.decodeVin(result.vin, catalogRepository)
                    }
                    is com.example.protocol.VinSelectionResult.Ambiguous -> {
                        val fallback = settingsRepository.savedVin.value
                        if (!fallback.isNullOrBlank()) {
                            _vehicleVin.value = fallback
                            _vinDecodeResult.value = com.example.protocol.VinDecoder.decodeVin(fallback, catalogRepository)
                        } else {
                            _vehicleVin.value = "VIN Ambiguous"
                            _vinDecodeResult.value = null
                        }
                    }
                    is com.example.protocol.VinSelectionResult.Unavailable -> {
                        val fallback = settingsRepository.savedVin.value
                        if (!fallback.isNullOrBlank()) {
                            _vehicleVin.value = fallback
                            _vinDecodeResult.value = com.example.protocol.VinDecoder.decodeVin(fallback, catalogRepository)
                        } else {
                            _vehicleVin.value = "VIN Unavailable"
                            _vinDecodeResult.value = null
                        }
                    }
                }

            } catch (e: Exception) {
                val fallback = settingsRepository.savedVin.value
                if (!fallback.isNullOrBlank()) {
                    _vehicleVin.value = fallback
                    _vinDecodeResult.value = com.example.protocol.VinDecoder.decodeVin(fallback, catalogRepository)
                } else {
                    _vehicleVin.value = "Failed to parse VIN"
                    _vinDecodeResult.value = null
                }
            }
        }
    }
    val transactionCount: StateFlow<Long> = obdScheduler.transactionCount
    val canResponseCount: StateFlow<Long> = obdScheduler.canResponseCount
    val errorCount: StateFlow<Long> = obdScheduler.errorCount
    val liveDecodedMap: StateFlow<Map<String, String>> = obdScheduler.liveDecodedMap
    val liveNumericMap: StateFlow<Map<String, Double>> = obdScheduler.liveNumericMap

    /**
     * Authoritative vehicle-only steering wheel angle telemetry state.
     * Guaranteed to never emit synthetic, fabricated, or unverified data.
     * Strictly queries Method A: Extended UDS Diagnostic Queries (Service 0x22).
     * Evaluates live UDS EPS DID 0200 (Module 44), UDS ABS DID 02B2 (Module 03), and J1979-2.
     */
    val steeringAngleState: StateFlow<com.example.ui.components.SteeringAngleData> =
        combine(
            obdScheduler.liveNumericMap,
            obdScheduler.liveDecodedMap,
            connectionState
        ) { numMap, decodedMap, conn ->
            val isConnected = conn == ConnectionState.CONNECTED
            // Priority resolution: Strictly UDS Service 0x22 DIDs first
            val pids = listOf("220200", "2202B2", "22F40D", "01B5")
            var activePid: String? = null
            var angleVal: Double? = null
            for (p in pids) {
                val v = numMap[p]
                if (v != null) {
                    activePid = p
                    angleVal = v
                    break
                }
            }

            val decodedStr = activePid?.let { decodedMap[it] }
            val isStale = decodedStr?.contains("(stale)") == true

            com.example.ui.components.SteeringAngleData(
                rawAngleDeg = angleVal,
                isFresh = isConnected && angleVal != null && !isStale,
                isConnected = isConnected,
                lastUpdateMs = System.currentTimeMillis(),
                sourceName = when (activePid) {
                    "220200" -> "UDS Service 0x22 DID 0200 (EPS J500 Module 44)"
                    "2202B2" -> "UDS Service 0x22 DID 02B2 (ABS J104 Module 03)"
                    "22F40D" -> "UDS Service 0x22 DID F40D (VAG Direct SAS)"
                    "01B5" -> "SAE J1979-2 Mode 01 PID B5 (ESC)"
                    else -> "UDS Service 0x22 DID 0200 (Module 44)"
                }
            )
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            com.example.ui.components.SteeringAngleData(sourceName = "UDS Service 0x22 DID 0200 (Module 44)")
        )
    val pidRawHistory: StateFlow<Map<String, List<TransactionRecord>>> = obdScheduler.pidRawHistory
    val lastTransaction: StateFlow<TransactionRecord?> = obdScheduler.lastTransaction

    fun lastCanRxAgeMs(): Long = obdScheduler.lastSuccessfulCanRxAgeMs()

    // Powertrain Intelligence & Trust Model Streams
    val liveTelemetryMap = obdScheduler.liveTelemetryMap
    /** Per-PID capability verdicts so dashboard tiles can say WHY a value is missing. */
    val pidCapabilities = obdScheduler.capabilityManager.capabilitiesFlow
    val realtimeEconomy = obdScheduler.realtimeEconomy
    val tripEconomy = obdScheduler.tripEconomy
    val drivingState = obdScheduler.drivingState
    val transmissionState = obdScheduler.transmissionState
    val ecuDiscoveryReport = obdScheduler.ecuDiscoveryManager.discoveryReport
    val isDiscoveringEcus = obdScheduler.ecuDiscoveryManager.isDiscovering
    val discoveryProgressText = obdScheduler.ecuDiscoveryManager.discoveryProgressText

    fun runEcuDiscovery() {
        val transport = activeTransport ?: return
        if (!transport.isConnected) return
        viewModelScope.launch {
            obdScheduler.ecuDiscoveryManager.runDiscovery(transport)
        }
    }

    // PID Discovery & Availability Scanner
    val pidDiscoveryService = AppContainer.pidDiscoveryService
    val pidScanStatus = pidDiscoveryService.status
    val isPidScanning = pidDiscoveryService.isScanning
    val isPidValidating = pidDiscoveryService.isValidating
    val pidScanProgress = pidDiscoveryService.progress
    val pidScanRangeText = pidDiscoveryService.currentRangeText
    val discoveredPids = pidDiscoveryService.discoveredPids
    val validatedPids = pidDiscoveryService.validatedPids
    val discoveredSupportedCount = pidDiscoveryService.supportedPidsCount
    val validatedPidsCount = pidDiscoveryService.validatedPidsCount
    val discoveredEcus = pidDiscoveryService.discoveredEcus
    val pidScanErrorMessage = pidDiscoveryService.errorMessage
    val pidScanRawLogs = pidDiscoveryService.rawLogEntries
    val discoveredRanges = pidDiscoveryService.discoveredRanges

    fun startPidScan() {
        val transport = activeTransport
        if (transport == null || !transport.isConnected) {
            pidDiscoveryService.startScan(
                transport ?: SimulationTransport(),
                viewModelScope
            )
            return
        }

        viewModelScope.launch {
            val wasPolling = obdScheduler.isPolling.value
            if (wasPolling) {
                obdScheduler.stopPolling()
            }
            pidDiscoveryService.startScan(transport, viewModelScope)
        }
    }

    fun startDirectValidation() {
        val transport = activeTransport
        if (transport == null || !transport.isConnected) {
            pidDiscoveryService.startDirectValidation(
                transport ?: SimulationTransport(),
                viewModelScope
            )
            return
        }

        viewModelScope.launch {
            val wasPolling = obdScheduler.isPolling.value
            if (wasPolling) {
                obdScheduler.stopPolling()
            }
            pidDiscoveryService.startDirectValidation(transport, viewModelScope)
        }
    }

    fun stopPidScan() {
        pidDiscoveryService.stopScan()
    }

    fun clearPidScan() {
        pidDiscoveryService.clearResults()
    }

    fun exportDiscoveryReportJson(): String {
        val vin = vehicleVin.value?.takeIf { it.length == 17 } ?: obdScheduler.ecuDiscoveryManager.discoveryReport.value?.detectedEcus?.firstOrNull { !it.vin.isNullOrEmpty() }?.vin
        return pidDiscoveryService.exportDiscoveryReportJson(vehicleVin = vin)
    }

    fun exportDiscoveryReportCsv(): String {
        return pidDiscoveryService.exportDiscoveryReportCsv()
    }

    fun applyDiscoveredPidsToLiveData(): Int {
        val count = pidDiscoveryService.applySupportedPidsToLiveData(settingsRepository)
        val transport = activeTransport
        if (transport != null && transport.isConnected && !obdScheduler.isPolling.value) {
            obdScheduler.startPolling(viewModelScope, transport)
        }
        return count
    }

    fun resetTripEconomy() {
        obdScheduler.economyEngine.resetTrip()
    }

    val isRecording: StateFlow<Boolean> = recordingManager.isRecording
    val autoStopNotice: StateFlow<String?> = recordingManager.autoStopNotice

    /** Non-suspending snapshot for lifecycle hooks (battery-exemption prompt). */
    fun isSessionActiveNow(): Boolean =
        isRecording.value || connectionState.value == com.example.bluetooth.ConnectionState.CONNECTED
    val currentSessionMetadata: StateFlow<RecordingMetadata?> = recordingManager.currentSessionMetadata
    val currentTransactions: StateFlow<List<TransactionRecord>> = recordingManager.currentTransactions
    val savedRecordings: StateFlow<List<SavedRecording>> = recordingManager.savedRecordings

    // CRITICAL FIX: Added activeVehicleId for proper DTC association
    private val _activeVehicleId = MutableStateFlow<String?>(null)
    val activeVehicleId: StateFlow<String?> = _activeVehicleId.asStateFlow()

    val rawLogs: StateFlow<List<RawLogEntry>> = rawLogManager.logs

    val pollingMode: StateFlow<PollingSpeedMode> = settingsRepository.pollingMode
    val pidDefinitions: StateFlow<List<PidDefinition>> = settingsRepository.pidDefinitions
    val vehicleName: StateFlow<String> = settingsRepository.vehicleName

    fun setVehicleName(name: String) {
        settingsRepository.setVehicleName(name)
    }

    val canHeader: StateFlow<String> = settingsRepository.canHeader
    val sppUuid: StateFlow<String> = settingsRepository.sppUuid

    private val _manualCommandOutput = MutableStateFlow<String?>(null)
    val manualCommandOutput: StateFlow<String?> = _manualCommandOutput.asStateFlow()

    private val _manualCommandError = MutableStateFlow<String?>(null)
    val manualCommandError: StateFlow<String?> = _manualCommandError.asStateFlow()

    fun selectCanProtocol(protocol: com.example.model.CanProtocol) {
        if (_selectedCanProtocol.value != protocol) {
            _selectedCanProtocol.value = protocol
            obdScheduler.stopPolling()
            obdScheduler.resetCounters()
            AppContainer.protocolHealth.value = com.example.model.ProtocolHealth.UNKNOWN
            _protocolVerificationResult.value = null
        }
    }


    private val _isBatchTesting = MutableStateFlow(false)
    val isBatchTesting = _isBatchTesting.asStateFlow()

    private val _batchTestResults = MutableStateFlow<List<com.example.model.ProtocolVerificationResult>>(emptyList())
    val batchTestResults = _batchTestResults.asStateFlow()
    companion object {
        const val PROTOCOL_SETTLE_DELAY_MS = 400L
    }

    fun verifySelectedProtocol() {
        val transport = activeTransport ?: return
        if (!transport.isConnected) return
        
        viewModelScope.launch {
            AppContainer.protocolHealth.value = com.example.model.ProtocolHealth.TESTING
            obdScheduler.stopPolling()
            obdScheduler.resetCounters()
            
            transport.sendCommand("ATPC", 1000)
            kotlinx.coroutines.delay(PROTOCOL_SETTLE_DELAY_MS)
            
            val proto = _selectedCanProtocol.value
            transport.sendCommand(proto.atCommand, 1500)
            kotlinx.coroutines.delay(PROTOCOL_SETTLE_DELAY_MS)
            
            val result = executeProtocolVerification(transport, proto)
            
            _protocolVerificationResult.value = result
            AppContainer.protocolHealth.value = result.health
            
            if (result.health == com.example.model.ProtocolHealth.WORKING || result.health == com.example.model.ProtocolHealth.PARTIAL) {
                obdScheduler.startPolling(viewModelScope, transport)
            }
        }
    }

    private suspend fun executeProtocolVerification(transport: com.example.bluetooth.ElmTransport, proto: com.example.model.CanProtocol): com.example.model.ProtocolVerificationResult {
        // Set protocol
        transport.sendCommand(proto.atCommand, 1500L)
        kotlinx.coroutines.delay(200)

        // 015E/019D added 2026-09-12: fuel-rate PIDs were never validated, so the
        // capability gate skipped them forever and every trip logged 0.00 L.
        val pidsToTest = listOf("0100", "010C", "010D", "0105", "010B", "0111", "010F", "0142", "015E", "019D")
        var success = 0
        var timeout = 0
        var invalid = 0
        var unsupported = 0
        var canErrorCount = 0
        var totalTime = 0L
        var minTime = Long.MAX_VALUE
        var maxTime = Long.MIN_VALUE
        
        val pidResults = mutableListOf<com.example.model.PidTestResult>()
        
        // Warm up and negotiate
        transport.sendCommand("0100", 3000L)
        
        // Find resolved protocol if Auto
        var resolvedProto = proto
        if (proto.atCommand == "ATSP0") {
            val dpn = transport.sendCommand("ATDPN", 1000L)
            var dpnVal = dpn.rawText.trim().replace(">", "").trim()
            if (dpnVal.length > 0 && dpnVal.first().isLetter()) {
                dpnVal = dpnVal.substring(1) // sometimes "A6" for auto 6
            }
            if (dpnVal.isNotEmpty()) {
                val matched = com.example.model.CanProtocol.values().find { it.protocolNumber == dpnVal }
                if (matched != null) {
                    resolvedProto = matched
                }
            }
        }

        for (pid in pidsToTest) {
            val resp = transport.sendCommand(pid, 2000L)
            val duration = resp.durationMs
            
            if (duration > 0) {
                totalTime += duration
                if (duration < minTime) minTime = duration
                if (duration > maxTime) maxTime = duration
            }
            
            val expectedService = "41"
            val expectedPid = pid.substring(2)
            
            var respondingCanId: String? = null
            val hasEcuResponse = try {
                val reconstructed = com.example.protocol.IsoTpParser.reassembleLines(resp.lines)
                val expectedAck = 0x41
                val expectedPidInt = expectedPid.toIntOrNull(16) ?: -1
                val validMsg = reconstructed.find { msg ->
                    msg.reconstructedBytes.size >= 2 && msg.reconstructedBytes[0] == expectedAck && msg.reconstructedBytes[1] == expectedPidInt
                }
                if (validMsg != null) {
                    respondingCanId = validMsg.canId ?: "7E8"
                    true
                } else {
                    false
                }
            } catch (_: Exception) { false } || resp.lines.any { line -> 
                val cleanLine = line.replace(" ", "").uppercase()
                val expected = expectedService + expectedPid
                val idx = cleanLine.indexOf(expected)
                if (idx in 0..8) {
                    val possibleCanId = cleanLine.substring(0, idx).takeLast(3)
                    respondingCanId = if (possibleCanId.matches(Regex("^[0-9A-F]{3}$"))) possibleCanId else "7E8"
                    true
                } else false
            }
            
            val status = when {
                hasEcuResponse -> {
                    success++
                    if (expectedPid != "00") {
                        val ecu = respondingCanId ?: "7E8"
                        obdScheduler.capabilityManager.markPidValidated(ecu, expectedPid, com.example.model.CapabilityStatus.DIRECT_VALIDATED)
                    }
                    com.example.model.PidTestStatus.ECU_RESPONSE
                }
                resp.status == com.example.model.ResponseStatus.NO_DATA -> {
                    unsupported++
                    com.example.model.PidTestStatus.NO_DATA
                }
                resp.status == com.example.model.ResponseStatus.TIMEOUT -> {
                    timeout++
                    com.example.model.PidTestStatus.TIMEOUT
                }
                resp.status == com.example.model.ResponseStatus.CAN_ERROR || resp.status == com.example.model.ResponseStatus.BUS_INIT_ERROR -> {
                    canErrorCount++
                    com.example.model.PidTestStatus.CAN_ERROR
                }
                resp.status == com.example.model.ResponseStatus.UNABLE_TO_CONNECT || resp.status == com.example.model.ResponseStatus.MALFORMED -> {
                    invalid++
                    com.example.model.PidTestStatus.ADAPTER_ERROR
                }
                else -> {
                    invalid++
                    com.example.model.PidTestStatus.MALFORMED
                }
            }
            
            pidResults.add(
                com.example.model.PidTestResult(
                    txCommand = pid,
                    rxResponse = if (resp.lines.isNotEmpty()) resp.lines.joinToString(" ") else resp.rawText.trim(),
                    status = status,
                    latencyMs = duration
                )
            )
            
            kotlinx.coroutines.delay(100)
        }
        
        val avgTime = if (pidsToTest.isNotEmpty()) totalTime / pidsToTest.size else 0L
        
        // Protocol health categorization
        val health = when {
            success > 1 -> com.example.model.ProtocolHealth.WORKING
            success == 1 -> com.example.model.ProtocolHealth.PARTIAL
            canErrorCount > 0 || invalid > 0 || timeout == pidsToTest.size -> com.example.model.ProtocolHealth.NO_RESPONSE
            else -> com.example.model.ProtocolHealth.ADAPTER_ERROR
        }
        
        val appVer = com.example.BuildConfig.VERSION_NAME
        val appBuild = com.example.BuildConfig.VERSION_CODE
        val commit = com.example.BuildConfig.GIT_COMMIT
        
        return com.example.model.ProtocolVerificationResult(
            protocol = resolvedProto,
            successCount = success,
            timeoutCount = timeout,
            unsupportedCount = unsupported,
            invalidCount = invalid,
            canErrorCount = canErrorCount,
            totalRequests = pidsToTest.size,
            avgResponseTimeMs = avgTime,
            minResponseTimeMs = if (minTime == Long.MAX_VALUE) 0L else minTime,
            maxResponseTimeMs = if (maxTime == Long.MIN_VALUE) 0L else maxTime,
            health = health,
            pidResults = pidResults,
            appVersion = appVer,
            buildNumber = appBuild,
            commitHash = commit
        )
    }

    fun testAllCanProtocols() {
        val transport = activeTransport ?: return
        if (!transport.isConnected) return
        
        viewModelScope.launch {
            _isBatchTesting.value = true
            _batchTestResults.value = emptyList()
            obdScheduler.stopPolling()
            obdScheduler.resetCounters()
            
            val protocolsToTest = listOf(
                com.example.model.CanProtocol.ISO_15765_11B_500K,
                com.example.model.CanProtocol.ISO_15765_29B_500K,
                com.example.model.CanProtocol.ISO_15765_11B_250K,
                com.example.model.CanProtocol.ISO_15765_29B_250K
            )
            
            val results = mutableListOf<com.example.model.ProtocolVerificationResult>()
            
            for (proto in protocolsToTest) {
                transport.sendCommand("ATPC", 1000)
                kotlinx.coroutines.delay(PROTOCOL_SETTLE_DELAY_MS)
                transport.sendCommand(proto.atCommand, 1500)
                kotlinx.coroutines.delay(PROTOCOL_SETTLE_DELAY_MS)
                
                val result = executeProtocolVerification(transport, proto)
                results.add(result)
                _batchTestResults.value = results.toList()
                
                // Save to database
                val entity = com.example.data.db.entities.ProtocolTestResultEntity(
                    timestamp = System.currentTimeMillis(),
                    protocol = result.protocol.displayName,
                    atCommand = result.protocol.atCommand,
                    resultStatus = result.health.name,
                    ecuResponses = result.successCount,
                    canErrors = result.canErrorCount,
                    timeouts = result.timeoutCount,
                    averageLatency = result.avgResponseTimeMs,
                    appVersion = result.appVersion,
                    buildNumber = result.buildNumber,
                    gitCommit = result.commitHash
                )
                recordingManager.tripRepository.insertProtocolTestResult(entity)
                
                // Safety delay before testing next protocol
                kotlinx.coroutines.delay(500)
            }
            
            _isBatchTesting.value = false
            
            // Auto-select best protocol
            val best = rankProtocols(results).firstOrNull()
            if (best != null && (best.health == com.example.model.ProtocolHealth.WORKING || best.health == com.example.model.ProtocolHealth.PARTIAL)) {
                _selectedCanProtocol.value = best.protocol
                _protocolVerificationResult.value = best
                AppContainer.protocolHealth.value = best.health
                obdScheduler.startPolling(viewModelScope, transport)
            }
        }
    }

    private fun rankProtocols(results: List<com.example.model.ProtocolVerificationResult>): List<com.example.model.ProtocolVerificationResult> {
        return results.sortedWith(
            compareBy<com.example.model.ProtocolVerificationResult> { 
                when (it.health) {
                    com.example.model.ProtocolHealth.WORKING -> 0
                    com.example.model.ProtocolHealth.PARTIAL -> 1
                    com.example.model.ProtocolHealth.NO_RESPONSE -> 2
                    com.example.model.ProtocolHealth.ADAPTER_ERROR -> 3
                    else -> 4
                }
            }
            .thenByDescending { it.successCount }
            .thenBy { it.canErrorCount + it.invalidCount + it.timeoutCount }
            .thenBy { it.avgResponseTimeMs }
        )
    }

    fun connectDevice(deviceAddress: String) {
        viewModelScope.launch {
            obdScheduler.stopPolling()
            val uuid = try {
                UUID.fromString(sppUuid.value)
            } catch (_: Exception) {
                BluetoothManager.DEFAULT_SPP_UUID
            }
            val (success, transport) = bluetoothManager.connectToDevice(
                deviceAddress = deviceAddress,
                sppUuid = uuid,
                initSequence = settingsRepository.initCommands.value,
                rawLogListener = rawLogManager
            )
            if (success && transport != null) {
                activeTransport = transport
                fetchAdapterInfo(transport)
                performDashboardBootstrap(transport)
                obdScheduler.startPolling(viewModelScope, transport)
            }
        }
    }

    private suspend fun performDashboardBootstrap(transport: ElmTransport) {
        // 012F + 01A6 added 2026-09-23: first-trip fuel full-up (38.54L) missed because
        // ObdScheduler gated 012F as SLOW-tier UNKNOWN until 0120 bitmap resolved; bootstrap
        // validates them on connect so fuel + odo are LIVE_ELIGIBLE immediately.
        val pidsToTest = listOf("010C", "010D", "0105", "010B", "0111", "010F", "0142", "015E", "019D", "012F", "01A6")
        for (pid in pidsToTest) {
            val resp = transport.sendCommand(pid, 1000L)
            val expectedService = "41"
            val expectedPid = pid.substring(2)
            
            var respondingCanId: String? = null
            val hasEcuResponse = try {
                val reconstructed = com.example.protocol.IsoTpParser.reassembleLines(resp.lines)
                val expectedAck = 0x41
                val expectedPidInt = expectedPid.toIntOrNull(16) ?: -1
                val validMsg = reconstructed.find { msg ->
                    msg.reconstructedBytes.size >= 2 && msg.reconstructedBytes[0] == expectedAck && msg.reconstructedBytes[1] == expectedPidInt
                }
                if (validMsg != null) {
                    respondingCanId = validMsg.canId ?: "7E8"
                    true
                } else {
                    false
                }
            } catch (_: Exception) { false } || resp.lines.any { line -> 
                val cleanLine = line.replace(" ", "").uppercase()
                val expected = expectedService + expectedPid
                val idx = cleanLine.indexOf(expected)
                if (idx in 0..8) {
                    val possibleCanId = cleanLine.substring(0, idx).takeLast(3)
                    respondingCanId = if (possibleCanId.matches(Regex("^[0-9A-F]{3}$"))) possibleCanId else "7E8"
                    true
                } else false
            }
            
            if (hasEcuResponse) {
                val ecu = respondingCanId ?: "7E8"
                obdScheduler.capabilityManager.markPidValidated(ecu, expectedPid, com.example.model.CapabilityStatus.DIRECT_VALIDATED)
            }
        }
    }

    private suspend fun fetchAdapterInfo(transport: ElmTransport) {
        val voltageResp = transport.sendCommand("ATRV", 1000)
        _adapterVoltage.value = if (voltageResp.status == com.example.model.ResponseStatus.OK) voltageResp.rawText.trim() else null

        val firmwareResp = transport.sendCommand("ATI", 1000)
        val fw = if (firmwareResp.status == com.example.model.ResponseStatus.OK) firmwareResp.rawText.trim() else null
        _adapterFirmware.value = fw

        val at1Resp = transport.sendCommand("AT@1", 1000).rawText.trim()
        val at2Resp = transport.sendCommand("AT@2", 1000).rawText.trim()
        val stiResp = transport.sendCommand("STI", 1000).rawText.trim()

        val isStn = stiResp.isNotBlank() && !stiResp.contains("?") && !stiResp.contains("ERROR") &&
                (stiResp.contains("STN") || stiResp.contains("OBDLink") || stiResp.contains("vLinker"))
        val isClone = (fw?.contains("v1.5", ignoreCase = true) == true) ||
                (fw?.contains("v2.1", ignoreCase = true) == true) ||
                at1Resp.contains("?") || at2Resp.contains("?")

        val label = when {
            transport is com.example.bluetooth.SimulationTransport -> "Virtual Simulation Adapter"
            isStn -> "STN Processor (${stiResp.take(16)})"
            !isClone && fw != null && fw.contains("v1.4") -> "PIC18F25K80 (${fw.take(14)})"
            isClone -> "Clone Device (${fw?.take(14) ?: "ELM327 v1.5"})"
            else -> fw?.take(16) ?: "ELM327 Compatible"
        }

        val desc = when {
            isStn -> "Authentic STN chip: High bandwidth, full multi-frame ISO-TP and custom CAN headers."
            !isClone && fw != null && fw.contains("v1.4") -> "Authentic PIC18F microchip: Reliable 500k CAN and standard UDS support."
            isClone -> "Counterfeit/budget clone: Uses 64-byte RAM buffer; recommended to use Safe or Normal polling mode."
            else -> "Standard OBD-II diagnostic interface."
        }

        _adapterHardwareClassification.value = AdapterHardwareClassification(
            rawFirmware = fw,
            isStn = isStn,
            isClone = isClone,
            label = label,
            description = desc
        )
    }

    fun startSimulationMode() {
        viewModelScope.launch {
            obdScheduler.stopPolling()
            val (success, transport) = bluetoothManager.startSimulationMode(
                initSequence = settingsRepository.initCommands.value,
                rawLogListener = rawLogManager
            )
            if (success) {
                activeTransport = transport
                fetchAdapterInfo(transport)
                performDashboardBootstrap(transport)
                obdScheduler.startPolling(viewModelScope, transport)
            }
        }
    }

    fun disconnect() {
        viewModelScope.launch {
            obdScheduler.stopPolling()
            bluetoothManager.disconnect()
            com.example.di.AppContainer.protocolHealth.value = com.example.model.ProtocolHealth.UNKNOWN
            _adapterHardwareClassification.value = null
            _adapterFirmware.value = null
            _adapterVoltage.value = null
            activeTransport = null
        }
    }

    fun togglePolling() {
        val transport = activeTransport ?: return
        if (isPolling.value) {
            obdScheduler.stopPolling()
        } else {
            obdScheduler.startPolling(viewModelScope, transport)
        }
    }

    /**
     * Keeps a logging session alive without the user touching the phone:
     *
     *  * every 10 s, if auto-connect is enabled and nothing is polling, ask [ObdQuickConnect]
     *    to (re)open the starred / recognised adapter - this is what makes recording resume
     *    after the adapter drops or the ignition cycle restarts;
     *  * every 2 s, if auto-record is enabled, start a recording as soon as the engine is
     *    running (rpm > 200) and save it once the engine has been off for a minute.
     *
     * The record loop runs [com.example.service.AutoRecordPolicy], the SAME pure rule the
     * keep-alive service runs, so the two supervisors can never disagree about when a drive starts
     * or ends. `startRecording` and `stopRecording` here still do the UI-side work (ride X-ray
     * reset, duration timer, insight persistence) that the service cannot do.
     *
     * These loops stop with the app UI - but the service now runs both of them for as long as the
     * process lives, which is what makes "even in background all ways it should run and record"
     * true rather than a claim in a comment. Android Auto runs its own supervisor while the car
     * screen is visible.
     */
    fun startSessionAutomation() {
        viewModelScope.launch {
            while (isActive) {
                if (settingsRepository.autoConnect.value && !obdScheduler.isPolling.value) {
                    try {
                        ObdQuickConnect.connectPairedAdapterAndPoll(viewModelScope) { message ->
                            _automationMessage.value = message
                        }
                    } catch (t: Exception) {
                        _automationMessage.value = t.message ?: "Auto-connect failed"
                    }
                }
                delay(10_000)
            }
        }
        viewModelScope.launch {
            var engineOffSinceMs = 0L
            while (isActive) {
                val rpm = obdScheduler.liveNumericMap.value["010C"]
                val recording = recordingManager.isRecording.value
                val now = android.os.SystemClock.elapsedRealtime()
                when (
                    com.example.service.AutoRecordPolicy.decide(
                        rpm = rpm,
                        isRecording = recording,
                        isPolling = obdScheduler.isPolling.value,
                        autoRecordEnabled = settingsRepository.autoRecord.value,
                        engineOffSinceMs = engineOffSinceMs,
                        nowMs = now,
                        sessionAgeMs = recordingManager.currentSessionAgeMs(now)
                    )
                ) {
                    // Resume, not reopen: a drive cut off by a process death moments ago
                    // continues in its own session - one drive, one trip.
                    com.example.service.AutoRecordPolicy.Decision.START_RECORDING ->
                        recordingManager.startOrResumeRecording()
                    com.example.service.AutoRecordPolicy.Decision.STOP_RECORDING -> stopRecording()
                    com.example.service.AutoRecordPolicy.Decision.NONE -> Unit
                }
                engineOffSinceMs = com.example.service.AutoRecordPolicy.nextEngineOffSince(
                    rpm, recording, engineOffSinceMs, now
                )
                // The Idle Start-Stop rule that used to be inline here (owner 2026-09-15, P0: a
                // fresh rpm <= 200 means the car is awake at a junction and gets a 5-minute grace,
                // while a MISSING rpm means the link went stale and gets 60 s) now lives in
                // AutoRecordPolicy, tested, and shared with the service supervisor. Keeping a second
                // copy of a timing rule is how the two supervisors would eventually disagree and
                // shred one drive into two trips.
                delay(2_000)
            }
        }
    }

    // ── Car Welcome voice (owner 2026-09-16): greet on OBD link connect, MacroDroid-style ──
    @Volatile private var lastWelcomeAtMs = 0L

    init {
        viewModelScope.launch {
            var prev = bluetoothManager.connectionState.value
            bluetoothManager.connectionState.collect { st ->
                val connected = st == com.example.bluetooth.ConnectionState.CONNECTED
                val connectEdge = connected && prev != com.example.bluetooth.ConnectionState.CONNECTED
                val disconnectEdge = !connected && prev == com.example.bluetooth.ConnectionState.CONNECTED
                prev = st
                if (connectEdge) maybeSpeakWelcome()
                // Log adapter traffic from the moment the link is up, not only while a trip is
                // being recorded (owner 2026-09-17: "it never ever loose the logs"). Frames that
                // arrive before auto-record starts used to exist only in the RAM ring buffer, so a
                // kill in that window left nothing on disk at all. A session log, once open, always
                // takes precedence and this is a no-op.
                if (connectEdge) runCatching { rawLogManager.startConnectionLogging() }
                if (disconnectEdge) runCatching { rawLogManager.stopConnectionLogging() }
            }
        }
    }

    private fun maybeSpeakWelcome() {
        val repo = settingsRepository
        if (!repo.welcomeEnabled.value) return
        val now = System.currentTimeMillis()
        // Re-spam guard: mid-drive link drops that auto-reconnect must not re-greet.
        if (!com.example.data.WelcomeSpeaker.shouldSpeak(lastWelcomeAtMs, now)) return
        lastWelcomeAtMs = now
        speakWelcomeNow()
    }

    // ── Fuelio import (owner 2026-09-16: "how i can import my data from fuelio") ──
    private val _fuelioImportNotice = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val fuelioImportNotice: kotlinx.coroutines.flow.StateFlow<String?> = _fuelioImportNotice.asStateFlow()

    fun importFuelioCsv(uri: android.net.Uri) {
        viewModelScope.launch {
            try {
                val text = getApplication<android.app.Application>().contentResolver.openInputStream(uri)?.use {
                    it.reader(java.nio.charset.StandardCharsets.UTF_8).readText()
                }
                if (text == null) {
                    _fuelioImportNotice.value = "Could not read that file - pick the CSV exported from Fuelio."
                    return@launch
                }
                val parsed = com.example.data.FuelioImporter.parse(text, System.currentTimeMillis())
                if (parsed.entries.isEmpty()) {
                    _fuelioImportNotice.value = "No fill-ups found in that file. In Fuelio: menu -> " +
                        "Backup -> Export to CSV (SD), then pick that CSV here."
                    return@launch
                }
                val fresh = com.example.data.FuelioImporter.dedupe(fuelLogRepository.entries(), parsed.entries)
                fresh.forEach { fuelLogRepository.add(it) }
                val dupes = parsed.entries.size - fresh.size
                _fuelioImportNotice.value = "Imported ${fresh.size} fill-up(s) from Fuelio" +
                    (if (dupes > 0) " - skipped $dupes already in your log" else "") +
                    ". They now feed km/L, cost/km and station stats."
            } catch (e: Exception) {
                _fuelioImportNotice.value = "Fuelio import failed: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    val welcomeVoices: kotlinx.coroutines.flow.StateFlow<List<com.example.data.WelcomeSpeaker.VoiceOption>> =
        com.example.di.AppContainer.welcomeSpeaker.voices
    val welcomeVoiceId: kotlinx.coroutines.flow.StateFlow<String?> =
        settingsRepository.welcomeVoiceId

    /** Settings voice picker: switch the TTS voice right now and persist the choice. */
    fun selectWelcomeVoice(id: String?) {
        settingsRepository.setWelcomeVoiceId(id)
        com.example.di.AppContainer.welcomeSpeaker.selectVoice(id)
    }

    /** Settings "Test voice" button: speaks immediately, ignoring the interval guard. */
    fun testWelcomeVoice() {
        speakWelcomeNow()
    }

    private fun speakWelcomeNow() {
        val repo = settingsRepository
        if (repo.welcomeVolumeEnabled.value) {
            com.example.di.AppContainer.welcomeSpeaker.setMediaVolumePercent(repo.welcomeVolumePct.value)
        }
        com.example.di.AppContainer.welcomeSpeaker.speak(
            com.example.data.WelcomeSpeaker.resolveMessage(repo.welcomeMessage.value, vehicleName.value)
        )
    }

    fun startRecording() {
        // The keep-alive service runs the same auto-record rule, so it may have opened this session
        // a tick earlier. Re-doing the UI-side reset then would wipe the ride X-ray of a drive that
        // is already being recorded and restart the duration timer at zero.
        if (recordingManager.isRecording.value) return
        // Fresh ride X-ray for this recording; the owner's mode tag (D/S/M) carries over.
        obdScheduler.rideRecorder.reset()
        insightsPersistedForRecording = false
        recordingManager.startRecording(
            vehicleName = vehicleName.value,
            vehicleId = _activeVehicleId.value,  // FIX: Pass vehicleId for proper association
            profileName = "India-Market 1.0 TSI (EA211)",
            adapterName = connectedDeviceName.value ?: "ELM327 v1.5",
            protocolName = "ISO 15765-4 CAN 11/500"
        )
        gpsManager.startTracking()
        _recordingDurationSeconds.value = 0L
        recordingTimerJob?.cancel()
        recordingTimerJob = viewModelScope.launch {
            while (recordingManager.isRecording.value) {
                delay(1000)
                _recordingDurationSeconds.value++
            }
        }
    }

    /**
     * Sets the currently active vehicle in the garage.
     * This is used to properly associate DTC records, trip logs, and other
     * vehicle-specific data with the correct vehicle.
     */
    fun setActiveVehicleId(vehicleId: String?) {
        _activeVehicleId.value = vehicleId
    }


    fun fetchActiveDtcs() {
        val transport = activeTransport ?: return
        if (!transport.isConnected) return
        
        viewModelScope.launch {
            // VW TP 2.0 (2026-09-14 cross-validation: Car Scanner's "Send Open session
            // request before DTC operations", enabled by default for VAG cars): open a
            // UDS extended diagnostic session first. Refusal (0x7F / NO DATA) is
            // tolerated - default-session reads still work on many ECUs.
            val sessResp = transport.sendCommand("10 03", 2000L)
            android.util.Log.i("OBDLogger/DTC", "UDS 10 03 open session -> ${sessResp.rawText.trim()}")
            val resp = transport.sendCommand("03", 5000L)
            val isoTp = com.example.protocol.IsoTpParser.reassembleLines(resp.lines)
            val allDtcs = mutableListOf<String>()
            for (msg in isoTp) {
                // FIX P0-5: Pass mode=0x03 so DtcDecoder validates response is 43 (positive Mode 03 ack)
                allDtcs.addAll(com.example.protocol.DtcDecoder.extractDtcs(msg.reconstructedPayloadHex, mode = 0x03))
            }
            saveDtcs(allDtcs.distinct(), "CONFIRMED")
        }
    }

    fun fetchPendingDtcs() {
        val transport = activeTransport ?: return
        if (!transport.isConnected) return

        viewModelScope.launch {
            val resp = transport.sendCommand("07", 5000L)
            val isoTp = com.example.protocol.IsoTpParser.reassembleLines(resp.lines)
            val allDtcs = mutableListOf<String>()
            for (msg in isoTp) {
                // FIX P0-5: Pass mode=0x07 so DtcDecoder validates response is 47 (positive Mode 07 ack)
                allDtcs.addAll(com.example.protocol.DtcDecoder.extractDtcs(msg.reconstructedPayloadHex, mode = 0x07))
            }
            saveDtcs(allDtcs.distinct(), "PENDING")
        }
    }

    /**
     * Clears DTC information from local cache only.
     * 
     * SAFETY: Mode 04 (Clear DTCs) is NEVER sent to the vehicle.
     * This app is strictly READ-ONLY diagnostic/logger - no control commands are permitted.
     * The SafetyValidator enforces this at the transport layer.
     * 
     * @see SafetyValidator - explicitly blocks CONTROL services including 04
     */
    fun clearDtcs() {
        // CRITICAL: This is a read-only diagnostic app.
        // Mode 04 is blocked by SafetyValidator at the transport layer.
        // This function only clears local UI state, NOT vehicle memory.
        // Cloud sync message is a read-only StateFlow from outside the manager;
        // route the update through the new public setter to keep encapsulation intact.
        cloudBackupManager.setStatusMessage("Local DTC cache cleared. Note: Vehicle DTC memory is READ-ONLY in this app.")
    }

    private suspend fun saveDtcs(dtcs: List<String>, status: String) {
        // FIX P0-6: Use the explicitly known vehicle (current session -> active selection).
        // Do NOT silently fall back to "first vehicle in the database" - that previously caused
        // DTCs read from one vehicle to be associated with another vehicle in a multi-vehicle garage.
        val currentSession = recordingManager.currentSessionMetadata.value
        val vehicleId: String? = currentSession?.vehicleId ?: activeVehicleId.value

        if (vehicleId == null) {
            // No active vehicle context. Refuse to silently attach diagnostic data to an
            // arbitrary vehicle. Surface a user-visible message instead.
            android.util.Log.w(
                "MainViewModel",
                "saveDtcs: No active vehicle - ${dtcs.size} DTC(s) NOT saved to avoid misattribution."
            )
            return
        }

        val tripId = currentSession?.sessionId
        val timestamp = System.currentTimeMillis()

        for (code in dtcs) {
            val entity = com.example.data.db.entities.DtcRecordEntity(
                vehicleId = vehicleId,
                tripId = tripId,
                timestamp = timestamp,
                code = code,
                description = decodeDtcDescription(code),
                status = status
            )
            recordingManager.tripRepository.insertDtcRecord(entity)
        }
    }

    /**
     * Decodes common OBD-II DTC codes to human-readable descriptions.
     * Returns generic "Diagnostic Trouble Code" for unknown codes.
     */
    /**
     * Decodes standard OBD-II and VAG / Škoda EA211 TSI specific DTC codes into human-readable descriptions.
     * Covers common EPC (Electronic Power Control), turbo boost, fuel pressure, throttle body,
     * ignition misfire, and sensor correlation faults.
     */
    private fun decodeDtcDescription(code: String): String {
        val known = mapOf(
            // P00xx - Fuel & Air Metering / Cam Timing
            "P0010" to "A Camshaft Position Actuator Circuit (Bank 1)",
            "P0011" to "A Camshaft Position - Timing Over-Advanced (Bank 1)",
            "P0012" to "A Camshaft Position - Timing Over-Retarded (Bank 1)",
            "P0016" to "Crankshaft - Camshaft Position Correlation (Bank 1 Sensor A)",
            "P0017" to "Crankshaft - Camshaft Position Correlation (Bank 1 Sensor B)",
            "P0087" to "Fuel Rail/System Pressure - Too Low (HPFP / Fuel Delivery)",
            "P0088" to "Fuel Rail/System Pressure - Too High",
            "P0090" to "Fuel Pressure Regulator Control Circuit",
            "P00AF" to "Turbocharger Boost Control Module A Performance",

            // P01xx - Fuel & Air Metering (Sensors)
            "P0100" to "Mass or Volume Air Flow Circuit",
            "P0101" to "Mass Air Flow Circuit Range/Performance",
            "P0102" to "Mass Air Flow Circuit Low Input",
            "P0103" to "Mass Air Flow Circuit High Input",
            "P0106" to "Manifold Absolute Pressure (MAP) Range/Performance",
            "P0107" to "Manifold Absolute Pressure (MAP) Low Input",
            "P0108" to "Manifold Absolute Pressure (MAP) High Input",
            "P0110" to "Intake Air Temperature Circuit",
            "P0115" to "Engine Coolant Temperature Circuit",
            "P0116" to "Engine Coolant Temperature Circuit Range/Performance",
            "P0117" to "Engine Coolant Temperature Circuit Low",
            "P0118" to "Engine Coolant Temperature Circuit High",
            "P0120" to "Throttle/Pedal Position Sensor A Circuit (EPC trigger)",
            "P0121" to "Throttle/Pedal Position Sensor A Range/Performance (EPC trigger)",
            "P0122" to "Throttle/Pedal Position Sensor A Low (EPC trigger)",
            "P0123" to "Throttle/Pedal Position Sensor A High (EPC trigger)",
            "P0128" to "Coolant Thermostat (Below Regulating Temperature)",
            "P0130" to "O2 Sensor Circuit (Bank 1 Sensor 1)",
            "P0133" to "O2 Sensor Circuit Slow Response (Bank 1 Sensor 1)",
            "P0135" to "O2 Sensor Heater Circuit (Bank 1 Sensor 1)",
            "P0136" to "O2 Sensor Circuit (Bank 1 Sensor 2)",
            "P0141" to "O2 Sensor Heater Circuit (Bank 1 Sensor 2)",
            "P0171" to "System Too Lean (Bank 1)",
            "P0172" to "System Too Rich (Bank 1)",
            "P0174" to "System Too Lean (Bank 2)",
            "P0175" to "System Too Rich (Bank 2)",
            "P0190" to "Fuel Rail Pressure Sensor Circuit",
            "P0191" to "Fuel Rail Pressure Sensor Range/Performance",
            "P0192" to "Fuel Rail Pressure Sensor Low",
            "P0193" to "Fuel Rail Pressure Sensor High",

            // P02xx - Fuel & Air (Injectors, Turbo, Throttle B)
            "P0220" to "Throttle/Pedal Position Sensor B Circuit (EPC trigger)",
            "P0221" to "Throttle/Pedal Position Sensor B Range/Performance (EPC trigger)",
            "P0222" to "Throttle/Pedal Position Sensor B Low (EPC trigger)",
            "P0223" to "Throttle/Pedal Position Sensor B High (EPC trigger)",
            "P0234" to "Turbocharger Overboost Condition (EPC / Limp Mode)",
            "P0236" to "Turbo Boost Sensor A Circuit Range/Performance",
            "P0237" to "Turbo Boost Sensor A Circuit Low",
            "P0238" to "Turbo Boost Sensor A Circuit High",
            "P0299" to "Turbocharger Underboost Condition (Wastegate / Boost Leak - EPC trigger)",

            // P03xx - Ignition System & Misfires
            "P0300" to "Random/Multiple Cylinder Misfire Detected (EPC / MIL trigger)",
            "P0301" to "Cylinder 1 Misfire Detected (Spark/Coil/Fuel - EPC trigger)",
            "P0302" to "Cylinder 2 Misfire Detected (Spark/Coil/Fuel - EPC trigger)",
            "P0303" to "Cylinder 3 Misfire Detected (Spark/Coil/Fuel - EPC trigger)",
            "P0304" to "Cylinder 4 Misfire Detected",
            "P0324" to "Knock Control System Error",
            "P0327" to "Knock Sensor 1 Circuit Low",
            "P0328" to "Knock Sensor 1 Circuit High",
            "P0335" to "Crankshaft Position Sensor A Circuit",
            "P0340" to "Camshaft Position Sensor A Circuit",
            "P0341" to "Camshaft Position Sensor A Range/Performance",

            // P04xx - Emissions & Auxiliary (Catalyst, EVAP)
            "P0420" to "Catalyst System Efficiency Below Threshold (Bank 1)",
            "P0440" to "Evaporative Emission Control System",
            "P0441" to "EVAP System Incorrect Purge Flow (N80 valve)",
            "P0442" to "EVAP System Small Leak Detected",
            "P0455" to "EVAP System Gross Leak Detected",
            "P0456" to "EVAP System Very Small Leak Detected",

            // P05xx - Speed, Idle & Brake Switch (VAG EPC triggers)
            "P0500" to "Vehicle Speed Sensor",
            "P0506" to "Idle Control System RPM Lower Than Expected",
            "P0507" to "Idle Control System RPM Higher Than Expected",
            "P0571" to "Brake Switch A Circuit Malfunction (Classic VAG EPC trigger)",

            // P07xx - Transmission
            "P0700" to "Transmission Control System Malfunction (MIL Request)",
            "P0703" to "Brake Switch B Circuit",
            "P0715" to "Input/Turbine Speed Sensor Circuit",
            "P0720" to "Output Speed Sensor Circuit",
            "P0730" to "Incorrect Gear Ratio",
            "P0741" to "Torque Converter Clutch Circuit Performance / Stuck Off",

            // P2xxx - Advanced Powertrain / Electronic Throttle / Turbo Actuator
            "P2101" to "Throttle Actuator Control Motor Range/Performance (EPC trigger)",
            "P2135" to "Throttle/Pedal Position Sensor A/B Correlation (EPC trigger)",
            "P2138" to "Throttle/Pedal Position Sensor D/E Correlation (EPC trigger)",
            "P2563" to "Turbo Boost Control Position Sensor Range/Performance (EA211 Wastegate Actuator EPC)",

            // B - Body
            "B1000" to "ECU Internal Failure",

            // C - Chassis
            "C0035" to "Left Front Wheel Speed Sensor Circuit",

            // U - Network / CAN Bus
            "U0001" to "High Speed CAN Communication Bus",
            "U0100" to "Lost Communication With ECM/PCM",
            "U0101" to "Lost Communication With TCM (Transmission Control Module)",
            "U0121" to "Lost Communication With ABS Control Module",
            "U0401" to "Invalid Data Received From ECM/PCM"
        )
        return known[code.uppercase()] ?: "Diagnostic Trouble Code ($code)"
    }

    fun stopRecording() {
        stopInitiatedHere = true
        viewModelScope.launch {
            recordingTimerJob?.cancel()
            gpsManager.stopTracking()
            if (!insightsPersistedForRecording) {
                insightsPersistedForRecording = true
                persistDriveInsights()
            }
            recordingManager.stopRecording()
            try {
                settingsRepository.driveTreeUri()?.let { tree ->
                    com.example.backup.DriveBackupClient.sendBackup(
                        getApplication(), android.net.Uri.parse(tree), recordingManager
                    )
                    settingsRepository.setLastBackupTimestamp(System.currentTimeMillis())
                }
            } catch (_: Exception) {}
            try {
                if (settingsRepository.googleAccountEmail.value != null) {
                    cloudBackupManager.performBackupNow()
                } else {
                    cloudBackupManager.performAutoBackupIfNeeded()
                }
            } catch (_: Exception) {}
            // A finished stop can reveal older orphaned raw logs (or fail partially) -
            // keep the recovery banner in Trips & Recordings up to date.
            refreshUnsavedRawLogs()
        }
    }

    // ── Unsaved raw-log recovery (owner 2026-09-15: "I logs my logs it didn't save
    // how to recover from mobile?") — the raw OBD log is flushed to disk every line, so
    // drives killed before STOP can be rebuilt from the phone itself, no PC needed. ──
    private val _unsavedRawLogs = MutableStateFlow<List<java.io.File>>(emptyList())
    val unsavedRawLogs: StateFlow<List<java.io.File>> = _unsavedRawLogs.asStateFlow()

    private val _isRecovering = MutableStateFlow(false)
    val isRecovering: StateFlow<Boolean> = _isRecovering.asStateFlow()

    /** Re-scans files/raw_logs for sessions that were never finalized (disk IO, off-main). */
    suspend fun refreshUnsavedRawLogs() {
        _unsavedRawLogs.value = try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                recordingManager.findUnsavedRawLogs()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private val _recoveryNotice = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val recoveryNotice: kotlinx.coroutines.flow.StateFlow<String?> = _recoveryNotice.asStateFlow()

    // ── AUTOMATIC recovery (owner 2026-09-17: "today logs not saved unable to recover it ...
    // it never ever loose the logs") ────────────────────────────────────────────────────
    //
    // Recovery used to be a banner on Trips & Recordings that had to be noticed and tapped. The
    // owner never saw it and a whole day of driving stayed unrecovered. It now runs by itself the
    // moment the app starts - and again whenever the keep-alive service is restarted by Android
    // after a kill, which needs no UI at all - rebuilding every session from the crash journal and
    // the raw logs.

    private val _autoRecoveryNotice = MutableStateFlow<String?>(null)
    val autoRecoveryNotice: StateFlow<String?> = _autoRecoveryNotice.asStateFlow()

    val isAutoRecovering: StateFlow<Boolean> = recordingManager.recoveryRunning

    private var autoRecoveryStarted = false

    /** Idempotent: safe from init, from a resume, and from the service at the same time. */
    fun runAutoRecovery() {
        if (autoRecoveryStarted) return
        autoRecoveryStarted = true
        viewModelScope.launch {
            val summary = try {
                // Resume window: journals cut off moments ago may belong to a drive still
                // running - the supervisors resume those; everything older is recovered now.
                recordingManager.recoverUnfinishedSessions(
                    com.example.data.SessionRecoveryPolicy.RESUME_WINDOW_MS
                )
            } catch (e: Exception) {
                null
            }
            if (summary != null) {
                _autoRecoveryNotice.value = summary.notice()
                _recoveryNotice.value = summary.notice()
                refreshUnsavedRawLogs()
            }
        }
        // Deferred sweep: a skipped resumable journal whose drive ended at the kill ages
        // out of the window while the app is open - finalize it then, without any tap.
        viewModelScope.launch {
            kotlinx.coroutines.delay(
                com.example.data.SessionRecoveryPolicy.RESUME_WINDOW_MS + 60_000L
            )
            runCatching {
                recordingManager.recoverUnfinishedSessions(
                    com.example.data.SessionRecoveryPolicy.RESUME_WINDOW_MS
                )
            }
        }
    }

    fun clearAutoRecoveryNotice() { _autoRecoveryNotice.value = null }

    fun forceRecoverAllNow() {
        if (_isRecovering.value) return
        viewModelScope.launch {
            _isRecovering.value = true
            try {
                val summary = recordingManager.recoverUnfinishedSessions(skipFreshMs = 0L)
                if (summary != null) {
                    _autoRecoveryNotice.value = summary.notice()
                    _recoveryNotice.value = summary.notice()
                } else {
                    _recoveryNotice.value = "No pending sessions found to recover."
                }
            } catch (e: Exception) {
                _recoveryNotice.value = "Recovery error: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _isRecovering.value = false
                refreshUnsavedRawLogs()
                recordingManager.loadSavedRecordings()
            }
        }
    }

    fun recoverRawLog(file: java.io.File) {
        if (_isRecovering.value) return
        viewModelScope.launch {
            _isRecovering.value = true
            try {
                val sid = com.example.analysis.RawLogRecovery.sessionIdOf(file.name) ?: file.name
                runCatching { recordingManager.recoverUnfinishedSessions(skipFreshMs = 0L) }
                val alreadySaved = recordingManager.savedRecordings.value.any { it.metadata.sessionId == sid }
                if (alreadySaved) {
                    _recoveryNotice.value = "Recovered session $sid from crash journal. It is now saved in Trips & Recordings."
                    return@launch
                }

                val outcome = recordingManager.recoverFromRawLog(file)
                _recoveryNotice.value = when (outcome) {
                    is com.example.data.RecordingManager.RecoveryOutcome.Recovered ->
                        "Recovered session ${outcome.sessionId} - ${outcome.samples} OBD lines " +
                            "rebuilt. It is now a normal trip in Trips & Recordings."
                    com.example.data.RecordingManager.RecoveryOutcome.NothingToRecover -> {
                        recordingManager.archiveUnrecoverableRawLog(file)
                        "Session $sid holds NO decodable OBD responses - the link was silent that " +
                            "whole time (engine off / adapter asleep), so there is no telemetry " +
                            "inside to rebuild. The raw log is kept under raw_logs/archived."
                    }
                    com.example.data.RecordingManager.RecoveryOutcome.AlreadyRecovered ->
                        "Session $sid was already recovered earlier - look for its 'Recovered Run' " +
                            "card in Trips & Recordings."
                    is com.example.data.RecordingManager.RecoveryOutcome.Failed ->
                        "Recovery failed: ${outcome.reason}"
                }
            } catch (e: Exception) {
                _recoveryNotice.value = "Recovery failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _isRecovering.value = false
                refreshUnsavedRawLogs()
            }
        }
    }

    fun dismissRawLog(file: java.io.File) {
        viewModelScope.launch {
            recordingManager.archiveUnrecoverableRawLog(file)
            _recoveryNotice.value = null
            refreshUnsavedRawLogs()
        }
    }

    // ── In-app updater (owner 2026-09-16: "update available I click it will automatically
    // fetch latest update from GitHub ... similar to playstore") ────────────────────────
    private val updateManager: UpdateManager by lazy { UpdateManager(getApplication()) }

    private val _updateState = MutableStateFlow(UpdateUiState())
    val updateState: StateFlow<UpdateUiState> = _updateState.asStateFlow()

    init {
        val priorDiag = com.example.update.UpdateInstallReceiver.consumePersistedDiagnostic(getApplication())
        if (!priorDiag.isNullOrBlank()) {
            _updateState.value = _updateState.value.copy(error = priorDiag)
        }
        viewModelScope.launch {
            com.example.update.UpdateInstallEvents.events.collect { event ->
                when (event) {
                    null -> Unit
                    is com.example.update.UpdateInstallEvents.Event.PendingUserConfirmation -> {
                        _updateState.value = _updateState.value.copy(
                            installing = false,
                            statusHint = "Tap \"Update\" in Android's confirmation sheet to finish installing.",
                            error = null
                        )
                    }
                    is com.example.update.UpdateInstallEvents.Event.Succeeded -> {
                        _updateState.value = _updateState.value.copy(
                            installing = false,
                            statusHint = "Update installed.",
                            stagedFile = null,
                            error = null
                        )
                    }
                    is com.example.update.UpdateInstallEvents.Event.Failed -> {
                        val report = event.report
                        _updateState.value = _updateState.value.copy(
                            installing = false,
                            statusHint = null,
                            stagedFile = if (report.shouldDeleteStagedApk) null else _updateState.value.stagedFile,
                            signatureMismatch = report.isSignatureConflict || _updateState.value.signatureMismatch,
                            error = report.userMessage
                        )
                    }
                }
            }
        }
    }

    /**
     * Checks the rolling GitHub Release for a newer build.
     * @param auto silent launch check - throttled to AppUpdateFeed.AUTO_CHECK_INTERVAL_MS.
     *             A manual tap is never throttled and always reports its outcome, so
     *             "up to date" and "could not reach GitHub" stay distinguishable.
     */
    fun checkForUpdate(auto: Boolean = false) {
        val current = _updateState.value
        if (current.checking || current.downloading || current.installing) return
        val now = System.currentTimeMillis()
        if (auto && !AppUpdateFeed.shouldAutoCheck(settingsRepository.lastUpdateCheckMs(), now)) return
        settingsRepository.setLastUpdateCheckMs(now)
        _updateState.value = current.copy(
            checking = true,
            error = null,
            statusHint = null,
            upToDate = false,
            // Manual checks originate on Settings -> App update, so keep the global launch
            // modal suppressed rather than popping a duplicate dialog over SettingsScreen.
            dismissed = if (auto) false else true
        )
        viewModelScope.launch {
            val installed = updateManager.installedVersionCode()
            val feed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { updateManager.fetchFeed() }.getOrNull()
            }
            val newer = AppUpdateFeed.isNewerThan(feed, installed)
            if (feed != null && !newer) {
                com.example.update.UpdateInstallReceiver.clearPersistedDiagnostic(getApplication())
            }
            _updateState.value = _updateState.value.copy(
                checking = false,
                lastCheckedAtMs = System.currentTimeMillis(),
                available = if (newer) feed else null,
                upToDate = feed != null && !newer,
                error = if (feed == null) {
                    "Could not reach the GitHub release feed - check the connection and try again."
                } else {
                    null
                }
            )
        }
    }

    /** Fetches the new APK in the background, then verifies its published SHA-256. */
    fun downloadUpdate() {
        val info: AppUpdateInfo = _updateState.value.available ?: return
        if (_updateState.value.downloading || _updateState.value.installing) return
        _updateState.value = _updateState.value.copy(
            downloading = true,
            installing = false,
            dismissed = true,
            statusHint = null,
            error = null,
            progress = null,
            downloadedBytes = 0L,
            totalBytes = info.sizeBytes
        )
        viewModelScope.launch {
            var lastPercent = -1
            val outcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    updateManager.download(info) { received, total ->
                        // Throttled to whole percent steps so progress does not recompose
                        // the screen hundreds of times per megabyte.
                        val percent = if (total > 0L) ((received * 100L) / total).toInt() else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            _updateState.value = _updateState.value.copy(
                                downloadedBytes = received,
                                totalBytes = total,
                                progress = AppUpdateFeed.progressFraction(received, total)
                            )
                        }
                    }
                }
            }
            outcome.onSuccess { apk ->
                val signaturesMatch = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    updateManager.installedSignatureMatchesApk(apk)
                }
                _updateState.value = _updateState.value.copy(
                    downloading = false,
                    progress = 1f,
                    stagedFile = apk,
                    signatureMismatch = signaturesMatch == false,
                    error = null
                )
                // A different signing key means the installer would fail with a cryptic
                // "App not installed", so stop and let the UI explain the one-time
                // reinstall instead of firing a dialog that cannot succeed.
                if (signaturesMatch != false) installUpdate()
            }.onFailure { e ->
                _updateState.value = _updateState.value.copy(
                    downloading = false,
                    installing = false,
                    progress = null,
                    stagedFile = null,
                    error = e.message ?: "Download failed"
                )
            }
        }
    }

    /** Streams the verified APK into Android's PackageInstaller.Session off the main thread. */
    fun installUpdate() {
        val apk = _updateState.value.stagedFile ?: return
        if (_updateState.value.installing) return
        if (!updateManager.canRequestPackageInstalls()) {
            _updateState.value = _updateState.value.copy(
                error = "Android blocks installs from this app until you allow " +
                    "\"Install unknown apps\" - opening that screen now."
            )
            updateManager.openInstallPermissionSettings()
            return
        }
        val targetVc = _updateState.value.available?.versionCode ?: 0
        _updateState.value = _updateState.value.copy(
            installing = true,
            dismissed = true,
            statusHint = "Staging verified APK into Android PackageInstaller…",
            error = null
        )
        viewModelScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { updateManager.install(apk, targetVc) }
            }
            result.onFailure { e ->
                _updateState.value = _updateState.value.copy(
                    installing = false,
                    statusHint = null,
                    error = e.message ?: "Could not open the installer: ${e.javaClass.simpleName}"
                )
            }
        }
    }

    /** Fallback FileProvider ACTION_VIEW installer if an OEM ROM blocks PackageInstaller.Session. */
    fun installUpdateAlternate() {
        val apk = _updateState.value.stagedFile ?: return
        if (!updateManager.canRequestPackageInstalls()) {
            _updateState.value = _updateState.value.copy(
                error = "Allow \"Install unknown apps\" first - opening that screen now."
            )
            updateManager.openInstallPermissionSettings()
            return
        }
        try {
            _updateState.value = _updateState.value.copy(
                statusHint = "Opened Android's file installer — tap Update there.",
                error = null
            )
            updateManager.installViaLegacyViewIntent(apk)
        } catch (e: Exception) {
            _updateState.value = _updateState.value.copy(
                error = "Alternate installer failed: ${e.message ?: e.javaClass.simpleName}"
            )
        }
    }

    /** Opens the direct GitHub Release `.apk` URL in the phone's default browser. */
    fun openUpdateInBrowser() {
        val url = _updateState.value.available?.apkUrl ?: com.example.BuildConfig.UPDATE_APK_URL
        runCatching { updateManager.openApkDownloadInBrowser(url) }
            .onFailure { e ->
                _updateState.value = _updateState.value.copy(
                    error = "Could not open browser: ${e.message ?: e.javaClass.simpleName}"
                )
            }
    }

    /** Owner dismissed the launch prompt for this app session; Settings still offers it. */
    fun dismissUpdatePrompt() {
        _updateState.value = _updateState.value.copy(dismissed = true)
    }

    /** Clears a reported failure so the update card returns to its idle state. */
    fun clearUpdateError() {
        _updateState.value = _updateState.value.copy(error = null)
    }

    /**
     * Manual requirement: coasting behaviour + mileage are SAVED and X95-vs-regular evidence
     * spans refuels/restarts. DriveAnalytics is memory-only, so at the end of every recording
     * the completed coast session and any closed tank segments are appended to the durable
     * insight logs. Never allowed to break the stop path.
     */
    private fun persistDriveInsights() {
        try {
            val snap = obdScheduler.driveAnalytics.snapshot.value
            // IST with offset (owner 2026-09-17): coast/ride insight logs carry the owner's clock.
            val nowUtc = com.example.data.RecordTime.stamp()
            if (snap.coast.totalSeconds >= 30.0 || snap.coast.totalDistanceM >= 200.0) {
                settingsRepository.appendCoastLog(DriveInsightsStore.encodeCoast(nowUtc, snap.coast))
            }
            val ride = obdScheduler.rideRecorder.summary(nowUtc)
            if (ride.durationSec >= 60.0 && ride.distanceKm >= 0.5) {
                settingsRepository.appendRideLog(com.example.analysis.RideCodec.encode(ride))
            }
            val persistedStarts = settingsRepository.readTankLog()
                .mapNotNull { DriveInsightsStore.decodeTank(it)?.dedupKey }
                .toSet()
            snap.tanks.filter { it.endMonotonicMs != null }.forEach { tank ->
                if (tank.startMonotonicMs.toString() !in persistedStarts) {
                    settingsRepository.appendTankLog(DriveInsightsStore.encodeTank(nowUtc, tank))
                }
            }
        } catch (e: Exception) {
            // Insight persistence is best-effort; stopping the recording always wins.
        }
    }

    private val _quickAdd = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** Quick-Add FAB target consumed once by the destination screen to auto-open its dialog. */
    fun setQuickAdd(tag: String) { _quickAdd.value = tag }

    fun takeQuickAdd(tag: String): Boolean {
        if (_quickAdd.value == tag) { _quickAdd.value = null; return true }
        return false
    }

    /** Due-item summary notification (services, documents, reminders) at app start. */
    fun refreshDueNotifications() {
        if (!settingsRepository.remindersEnabled.value) return
        val now = System.currentTimeMillis()
        val day = 24L * 60 * 60 * 1000L
        val lines = mutableListOf<String>()
        maintenanceRepository.dueStates(now)
            .filter { it.status == com.example.data.MaintenanceCatalog.DueStatus.OVERDUE }
            .forEach { lines.add("Overdue: ${it.item.label}") }
        documentRepository.expiringWithin(30, now)
            .forEach { (doc, ms) -> lines.add(if (ms < 0) "Expired: ${doc.type}" else "Expiring in ${ms / day} d: ${doc.type}") }
        reminderRepository.due(now).forEach { lines.add("Reminder due: ${it.title}") }
        if (lines.isNotEmpty()) com.example.data.NoticeManager.postSummary(getApplication(), lines)

        // Weekly check-in: if nothing was logged for 7+ days (and we have not nagged this week),
        // post a low-priority nudge - VehIQ's inactivity reminder, opt-out in the Reminders hub.
        if (settingsRepository.weeklyCheckInEnabled.value) {
            val week = 7L * 24 * 60 * 60 * 1000
            val lastActivity = maxOf(
                fuelLogRepository.entries().maxOfOrNull { it.idMs } ?: 0L,
                maintenanceRepository.logs().maxOfOrNull { it.dateMs } ?: 0L,
                expenseRepository.entries().maxOfOrNull { it.idMs } ?: 0L
            )
            val sinceLastNag = now - settingsRepository.lastCheckInNotifiedMs()
            if (lastActivity > 0L && now - lastActivity > week && sinceLastNag > week) {
                val inactiveDays = ((now - lastActivity) / day).toInt()
                com.example.data.NoticeManager.postCheckIn(getApplication(), inactiveDays)
                settingsRepository.setLastCheckInNotifiedMs(now)
            }
        }
    }

    /** Owner logged a refuel grade: stamp the next OBD tank segment with ground truth. */
    fun tagFuelGrade(grade: String) {
        obdScheduler.driveAnalytics.fuelQuality.pendingGrade = grade
    }

    /** Saved coasting sessions, newest first (Insights screen history rows). */
    fun coastHistory(): List<DriveInsightsStore.CoastLogEntry> =
        settingsRepository.readCoastLog().mapNotNull { DriveInsightsStore.decodeCoast(it) }.take(8)

    /**
     * Cross-trip trend points (avg rpm/speed/load/torque + idle model-vs-actual) for the
     * Trips tab charts. Computed from stored Room telemetry samples, falling back to disk
     * sample files when Room has 0 rows for a trip.
     *
     * @param limit Maximum trips to include (0 = all saved trips).
     */
    suspend fun computeTripTrends(limit: Int = 0): List<com.example.analysis.TripTrendPoint> = withContext(Dispatchers.IO) {
        val hiddenIds = recordingManager.tripRepository.hiddenTripIds()
        val allSaved = savedRecordings.value.filter { it.metadata.sessionId !in hiddenIds }
        val targetRecordings = if (limit > 0) allSaved.take(limit) else allSaved
        if (targetRecordings.isEmpty()) return@withContext emptyList()

        val repo = recordingManager.tripRepository
        val trendPids = com.example.analysis.TripTrendAnalyzer.TREND_PROJECTION_PIDS
        // Never load every trip's Room rows at once: even a few long recordings can exceed
        // Android's heap. Analyze one trip, retain only its small trend result.
        val result = mutableListOf<com.example.analysis.TripTrendPoint>()
        for (rec in targetRecordings) {
            val id = rec.metadata.sessionId
            val rows = repo.samplesForTripPids(id, trendPids)
            val points = if (rows.isNotEmpty()) rows.map {
                com.example.analysis.TripTrendAnalyzer.Sample(id,
                    if (it.pid.length == 2) "01${it.pid.uppercase()}" else it.pid.uppercase(), it.timestamp, it.numericValue)
            } else samplePointsFromDisk(id).map {
                com.example.analysis.TripTrendAnalyzer.Sample(id,
                    com.example.analysis.TripFuelSummary.normalizePidKey(it.pid), it.timestampMs, it.value)
            }
            result.addAll(com.example.analysis.TripTrendAnalyzer.analyze(points))
        }
        result.sortedBy { it.startTs }
    }

    /** Saved ride X-rays, newest first (behaviour + gears + elevation per ride). */
    // ---- AC & climate behaviour (additive 2026-09-09) ----
    val acSetTempC: StateFlow<Double> = settingsRepository.acSetTempC
    val acAutoMode: StateFlow<Boolean> = settingsRepository.acAutoMode

    fun setAcSetTempC(value: Double) = settingsRepository.setAcSetTempC(value)
    fun setAcAutoMode(enabled: Boolean) = settingsRepository.setAcAutoMode(enabled)

    /** Cross-ride learned AC-on vs AC-off economy from tagged ride summaries. */
    data class AcLearning(val onKmL: Double, val offKmL: Double, val rides: Int)

    data class CodingLabResult(val raw: String, val payloadHex: String?, val ascii: String?, val nrc: String?)

    data class UdsDiscoveredDid(
        val didHex: String,
        val header: String,
        val payloadHex: String,
        val ascii: String,
        val parameterName: String?,
        val timestamp: Long = System.currentTimeMillis()
    )

    data class UdsModuleDtcSummary(
        val header: String,
        val moduleName: String,
        val dtcs: List<com.example.protocol.UdsDtcRecord>,
        val status: String
    )

    private val _udsDiscoveredDids = MutableStateFlow<List<UdsDiscoveredDid>>(emptyList())
    val udsDiscoveredDids: StateFlow<List<UdsDiscoveredDid>> = _udsDiscoveredDids.asStateFlow()

    private val _isUdsScanning = MutableStateFlow(false)
    val isUdsScanning: StateFlow<Boolean> = _isUdsScanning.asStateFlow()

    private val _udsScanProgress = MutableStateFlow(0f)
    val udsScanProgress: StateFlow<Float> = _udsScanProgress.asStateFlow()

    private val _udsScanStatusText = MutableStateFlow("Ready to scan UDS DIDs")
    val udsScanStatusText: StateFlow<String> = _udsScanStatusText.asStateFlow()

    private val _udsMultiEcuDtcSummaries = MutableStateFlow<List<UdsModuleDtcSummary>>(emptyList())
    val udsMultiEcuDtcSummaries: StateFlow<List<UdsModuleDtcSummary>> = _udsMultiEcuDtcSummaries.asStateFlow()

    private val _isMultiEcuDtcScanning = MutableStateFlow(false)
    val isMultiEcuDtcScanning: StateFlow<Boolean> = _isMultiEcuDtcScanning.asStateFlow()

    private var udsScanJob: Job? = null

    fun startUdsRangeScan(header: String, startDid: Int, endDid: Int) {
        if (_isUdsScanning.value) return
        val transport = bluetoothManager.currentTransport() ?: return
        if (!transport.isConnected) {
            _udsScanStatusText.value = "Adapter disconnected - connect first"
            return
        }

        udsScanJob = viewModelScope.launch(Dispatchers.IO) {
            _isUdsScanning.value = true
            _udsDiscoveredDids.value = emptyList()
            _udsScanProgress.value = 0f
            val total = (endDid - startDid + 1).coerceAtLeast(1)
            val foundList = mutableListOf<UdsDiscoveredDid>()

            try {
                val headersToScan = if (header.equals("ALL", ignoreCase = true)) {
                    com.example.protocol.CodingLabCodec.ALL_MODULE_HEADERS
                } else {
                    listOf(header)
                }

                for (currentHeader in headersToScan) {
                    if (!isActive) break
                    val expectedRx = com.example.model.KylaqProtocolProfile.getExpectedRxId(currentHeader)
                    transport.sendCommand("ATSH $currentHeader", 900L)
                    if (expectedRx != null && !currentHeader.startsWith("7E")) {
                        val craResp = transport.sendCommand("ATCRA $expectedRx", 900L)
                        if (craResp.rawText.contains("?") || craResp.status != com.example.model.ResponseStatus.OK) {
                            transport.sendCommand("ATCM 700", 900L)
                            transport.sendCommand("ATCF 700", 900L)
                        }
                    } else {
                        val resetResp = transport.sendCommand("ATCRA", 900L)
                        transport.sendCommand("ATAR", 900L)
                        if (resetResp.rawText.contains("?") || resetResp.status != com.example.model.ResponseStatus.OK) {
                            transport.sendCommand("ATCM 000", 900L)
                            transport.sendCommand("ATCF 000", 900L)
                        }
                    }

                    for (didInt in startDid..endDid) {
                        if (!isActive) break
                        val didHex = "%04X".format(didInt)
                        val currentIndex = (didInt - startDid + 1)
                        _udsScanProgress.value = (currentIndex.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        _udsScanStatusText.value = "Scanning $currentHeader DID $didHex ($currentIndex/$total)"

                        val cmd = "22 ${didHex.take(2)} ${didHex.drop(2)}"
                        val resp = transport.sendCommand(cmd, 1500L)
                        val raw = resp.rawText.ifBlank { resp.lines.joinToString(" ") }

                        if (com.example.protocol.CodingLabCodec.classifyResponse(raw, didHex) == "POSITIVE") {
                            val payload = com.example.protocol.CodingLabCodec.decodePositive(resp.lines, didHex)
                                .ifBlank { com.example.protocol.CodingLabCodec.decodePositive(listOf(raw), didHex) }
                            val ascii = com.example.protocol.CodingLabCodec.hexToAscii(payload)
                            val recognizedName = com.example.model.DefaultPidDefinitions.getDefaults()
                                .firstOrNull { it.pid.equals(didHex, ignoreCase = true) }?.name
                            val hit = UdsDiscoveredDid(
                                didHex = didHex,
                                header = currentHeader,
                                payloadHex = payload,
                                ascii = ascii,
                                parameterName = recognizedName
                            )
                            foundList.add(hit)
                            _udsDiscoveredDids.value = foundList.toList()
                        }
                    }
                }
                transport.sendCommand("ATSH 7E0", 900L)
                transport.sendCommand("ATAR", 900L)
                transport.sendCommand("ATCRA", 900L)
                _udsScanStatusText.value = "Scan complete: ${foundList.size} valid DIDs discovered"
            } catch (e: Exception) {
                _udsScanStatusText.value = "Scan aborted: ${e.message}"
            } finally {
                _isUdsScanning.value = false
                _udsScanProgress.value = 1f
                runCatching {
                    val transport = bluetoothManager.currentTransport()
                    if (transport != null && transport.isConnected) {
                        transport.sendCommand("ATSH 7E0", 900L)
                        transport.sendCommand("ATAR", 900L)
                    }
                }
            }
        }
    }

    fun stopUdsRangeScan() {
        udsScanJob?.cancel()
        _isUdsScanning.value = false
        _udsScanStatusText.value = "Scan stopped by user"
    }

    fun scanFullVehicleUdsDtcs() {
        val transport = bluetoothManager.currentTransport() ?: return
        if (!transport.isConnected || _isMultiEcuDtcScanning.value) return

        viewModelScope.launch(Dispatchers.IO) {
            _isMultiEcuDtcScanning.value = true
            val summaries = mutableListOf<UdsModuleDtcSummary>()
            val allExtractedDtcs = mutableListOf<String>()

            try {
                for (header in com.example.protocol.CodingLabCodec.ALL_MODULE_HEADERS) {
                    val moduleName = com.example.protocol.CodingLabCodec.ecuNameForHeader(header)
                    val expectedRx = com.example.model.KylaqProtocolProfile.getExpectedRxId(header)
                    transport.sendCommand("ATSH $header", 900L)
                    if (expectedRx != null && !header.startsWith("7E")) {
                        val craResp = transport.sendCommand("ATCRA $expectedRx", 900L)
                        if (craResp.rawText.contains("?") || craResp.status != com.example.model.ResponseStatus.OK) {
                            transport.sendCommand("ATCM 700", 900L)
                            transport.sendCommand("ATCF 700", 900L)
                        }
                    } else {
                        val resetResp = transport.sendCommand("ATCRA", 900L)
                        transport.sendCommand("ATAR", 900L)
                        if (resetResp.rawText.contains("?") || resetResp.status != com.example.model.ResponseStatus.OK) {
                            transport.sendCommand("ATCM 000", 900L)
                            transport.sendCommand("ATCF 000", 900L)
                        }
                    }

                    // 19 02 09: UDS ReadDTCInformation reportDTCByStatusMask (0x09: confirmed + pending)
                    val resp = transport.sendCommand("19 02 09", 2500L)
                    val raw = resp.rawText.ifBlank { resp.lines.joinToString(" ") }
                    val dtcs = com.example.protocol.DtcDecoder.extractUdsDtcs(raw)

                    val statusStr = when {
                        resp.status == com.example.model.ResponseStatus.NO_DATA || raw.contains("NO DATA") ->
                            "NO RESPONSE / OFFLINE"
                        resp.status == com.example.model.ResponseStatus.TIMEOUT || raw.contains("TIMEOUT") ->
                            "TIMEOUT (Gated)"
                        raw.contains("7F 19") || raw.contains("7F19") ->
                            "SESSION RESTRICTED"
                        dtcs.isNotEmpty() ->
                            "${dtcs.size} DTC(s) DETECTED"
                        resp.status == com.example.model.ResponseStatus.OK && (raw.contains("59") || resp.lines.any { it.contains("59") }) ->
                            "HEALTHY (0 DTCs)"
                        else ->
                            "NO RESPONSE / OFFLINE"
                    }

                    summaries.add(
                        UdsModuleDtcSummary(
                            header = header,
                            moduleName = moduleName,
                            dtcs = dtcs,
                            status = statusStr
                        )
                    )

                    for (d in dtcs) {
                        allExtractedDtcs.add(d.formattedCode)
                    }
                }
                transport.sendCommand("ATSH 7E0", 900L)
                transport.sendCommand("ATAR", 900L)
                transport.sendCommand("ATCRA", 900L)
                _udsMultiEcuDtcSummaries.value = summaries
                if (allExtractedDtcs.isNotEmpty()) {
                    saveDtcs(allExtractedDtcs.distinct(), "CONFIRMED (UDS Multi-ECU)")
                }
            } catch (e: Exception) {
                android.util.Log.e("MainViewModel", "scanFullVehicleUdsDtcs error: ${e.message}")
            } finally {
                _isMultiEcuDtcScanning.value = false
                runCatching {
                    val transport = bluetoothManager.currentTransport()
                    if (transport != null && transport.isConnected) {
                        transport.sendCommand("ATSH 7E0", 900L)
                        transport.sendCommand("ATAR", 900L)
                    }
                }
            }
        }
    }

    /** Read-only UDS 0x22 explorer (SafetyValidator blocks every write service). */
    suspend fun codingLabRead(header: String, did: String): CodingLabResult {
        val transport = bluetoothManager.currentTransport()
            ?: return CodingLabResult("NOT CONNECTED - connect the adapter first.", null, null, null)
        val request = com.example.protocol.CodingLabCodec.readRequest(did)
        val validation = com.example.protocol.SafetyValidator.validateCommand(request)
        if (validation is com.example.protocol.ValidationResult.Rejected) {
            return CodingLabResult("SAFETY: ${validation.reason}", null, null, null)
        }
        val expectedRx = com.example.model.KylaqProtocolProfile.getExpectedRxId(header)
        transport.sendCommand("ATSH $header", 1200L)
        if (expectedRx != null && !header.startsWith("7E")) {
            val craResp = transport.sendCommand("ATCRA $expectedRx", 1200L)
            if (craResp.rawText.contains("?") || craResp.status != com.example.model.ResponseStatus.OK) {
                transport.sendCommand("ATCM 700", 1200L)
                transport.sendCommand("ATCF 700", 1200L)
            }
        } else {
            val resetResp = transport.sendCommand("ATCRA", 1200L)
            transport.sendCommand("ATAR", 1200L)
            if (resetResp.rawText.contains("?") || resetResp.status != com.example.model.ResponseStatus.OK) {
                transport.sendCommand("ATCM 000", 1200L)
                transport.sendCommand("ATCF 000", 1200L)
            }
        }
        val readCmd = if (did.length == 4) "22 ${did.take(2)} ${did.drop(2)}" else request
        val resp = transport.sendCommand(readCmd, 2500L)
        transport.sendCommand("ATSH 7E0", 1200L)
        transport.sendCommand("ATAR", 1200L)
        transport.sendCommand("ATCRA", 1200L)
        val raw = resp.rawText.ifBlank { resp.lines.joinToString(" | ") }
        val nrc = com.example.protocol.CodingLabCodec.negativeNrc(raw)
        val payload = if (nrc == null) {
            com.example.protocol.CodingLabCodec.decodePositive(resp.lines, did)
                .ifBlank { com.example.protocol.CodingLabCodec.decodePositive(listOf(raw), did).ifBlank { null } }
        } else null
        return CodingLabResult(
            raw = raw.ifBlank { "[no response]" },
            payloadHex = payload,
            ascii = payload?.let { com.example.protocol.CodingLabCodec.hexToAscii(it) },
            nrc = nrc?.let { com.example.protocol.CodingLabCodec.nrcName(it) }
        )
    }

    data class SweepHit(val header: String, val kind: String, val detail: String)

    /** Passive 0x22 F190 sweep across the conventional UDS headers - discovers which modules answer. */
    suspend fun codingLabSweep(): List<SweepHit> {
        val transport = bluetoothManager.currentTransport()
            ?: return listOf(SweepHit("--", "NO_ADAPTER", "Connect the ELM327 adapter first."))
        val out = mutableListOf<SweepHit>()
        for (h in com.example.protocol.CodingLabCodec.SWEEP_HEADERS) {
            val expectedRx = com.example.model.KylaqProtocolProfile.getExpectedRxId(h)
            transport.sendCommand("ATSH $h", 900L)
            if (expectedRx != null && !h.startsWith("7E")) {
                val craResp = transport.sendCommand("ATCRA $expectedRx", 900L)
                if (craResp.rawText.contains("?") || craResp.status != com.example.model.ResponseStatus.OK) {
                    transport.sendCommand("ATCM 700", 900L)
                    transport.sendCommand("ATCF 700", 900L)
                }
            } else {
                val resetResp = transport.sendCommand("ATCRA", 900L)
                transport.sendCommand("ATAR", 900L)
                if (resetResp.rawText.contains("?") || resetResp.status != com.example.model.ResponseStatus.OK) {
                    transport.sendCommand("ATCM 000", 900L)
                    transport.sendCommand("ATCF 000", 900L)
                }
            }
            val r = transport.sendCommand("22 F1 90", 2000L)
            val raw = r.rawText.ifBlank { r.lines.joinToString(" ") }
            when (val kind = com.example.protocol.CodingLabCodec.classifyResponse(raw, "F190")) {
                "POSITIVE" -> {
                    val payload = com.example.protocol.CodingLabCodec.decodePositive(r.lines, "F190")
                        .ifBlank { com.example.protocol.CodingLabCodec.decodePositive(listOf(raw), "F190") }
                    out.add(SweepHit(h, kind, com.example.protocol.CodingLabCodec.hexToAscii(payload)))
                }
                else -> if (kind.startsWith("NRC")) {
                    out.add(SweepHit(h, kind, com.example.protocol.CodingLabCodec.nrcName(kind.removePrefix("NRC:"))))
                }
            }
        }
        transport.sendCommand("ATSH 7E0", 900L)
        transport.sendCommand("ATAR", 900L)
        transport.sendCommand("ATCRA", 900L)
        if (out.isEmpty()) out.add(SweepHit("--", "SILENT", "No module answered on any header (adapter asleep or car off)."))
        return out
    }

    fun triggerCloudBackupIfEnabled() {
        viewModelScope.launch { cloudBackupManager.performAutoBackupIfNeeded() }
    }

    fun acLearning(): AcLearning? {
        var onKm = 0.0; var onL = 0.0; var offKm = 0.0; var offL = 0.0; var n = 0
        for (r in rideHistory()) {
            if (r.acOnKm > 0.05 && r.acOnFuelL > 0.005 && r.acOffKm > 0.05 && r.acOffFuelL > 0.005) {
                onKm += r.acOnKm; onL += r.acOnFuelL; offKm += r.acOffKm; offL += r.acOffFuelL; n++
            }
        }
        if (n == 0) return null
        return AcLearning(onKm / onL, offKm / offL, n)
    }

    fun rideHistory(): List<com.example.analysis.RideBehaviorRecorder.RideSummary> =
        // deduped(): repairs ride logs written before the one-persist-per-recording guard
        // (an owner log from 2026-09-15 contained the same 70-min ride twice).
        com.example.analysis.RideCodec.deduped(
            settingsRepository.readRideLog().mapNotNull { com.example.analysis.RideCodec.decode(it) }
        ).take(8)

    /** Owner tags the selector position so gear logs carry D/S/M evidence (J1979 has no range PID). */
    fun setRideMode(tag: String) {
        obdScheduler.rideRecorder.modeTag =
            com.example.analysis.RideBehaviorRecorder.ModeTag.values()
                .firstOrNull { it.name == tag } ?: com.example.analysis.RideBehaviorRecorder.ModeTag.D
    }

    val rideMode: String get() = obdScheduler.rideRecorder.modeTag.name

    /**
     * Owner tags the climate state (J1979 exposes no AC-clutch/compressor PID on this ECU).
     * Per-ride economy is then split into AC-on / blower-only / AC-off buckets.
     */
    fun setRideAc(tag: String) {
        obdScheduler.rideRecorder.acTag =
            com.example.analysis.RideBehaviorRecorder.AcTag.values()
                .firstOrNull { it.name == tag } ?: com.example.analysis.RideBehaviorRecorder.AcTag.OFF
    }

    val rideAc: String get() = obdScheduler.rideRecorder.acTag.name

    /** Saved closed tank segments, newest first (X95-vs-regular history). */
    fun tankHistory(): List<DriveInsightsStore.TankLogEntry> =
        settingsRepository.readTankLog().mapNotNull { DriveInsightsStore.decodeTank(it) }.take(10)

    fun renameRecording(sessionId: String, newName: String) {
        recordingManager.renameRecording(sessionId, newName)
        triggerImmediateBackup()
    }

    fun deleteRecording(sessionId: String) {
        recordingManager.deleteRecording(sessionId)
        triggerImmediateBackup()
    }

    private val _isMerging = MutableStateFlow(false)
    val isMerging: StateFlow<Boolean> = _isMerging.asStateFlow()

    private val _mergeNotice = MutableStateFlow<String?>(null)
    val mergeNotice: StateFlow<String?> = _mergeNotice.asStateFlow()

    fun clearMergeNotice() { _mergeNotice.value = null }

    fun mergeRecordings(sessionIds: List<String>) {
        if (sessionIds.size < 2) {
            _mergeNotice.value = "Select at least 2 trips to merge."
            return
        }
        if (_isMerging.value) return
        viewModelScope.launch {
            _isMerging.value = true
            try {
                val saved = recordingManager.mergeSessions(sessionIds)
                _mergeNotice.value = if (saved != null) {
                    "Merged ${sessionIds.size} trips into '${saved.metadata.sessionName}' — ${saved.transactionCount} transactions, ${saved.metadata.sessionName}. Original legs retained."
                } else {
                    "Merge failed — no transactions found in selected trips."
                }
                if (saved != null) triggerImmediateBackup()
            } catch (e: Exception) {
                _mergeNotice.value = "Merge failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _isMerging.value = false
            }
        }
    }

    fun createManualTrip(request: com.example.ui.components.ManualTripRequest) {
        viewModelScope.launch {
            try {
                val saved = recordingManager.createManualReconstructedTrip(
                    title = request.title,
                    startOdoKm = request.startOdometerKm,
                    endOdoKm = request.endOdometerKm,
                    startMs = request.startTimestampMs,
                    durationSeconds = request.durationSeconds,
                    driveMode = request.driveMode,
                    acState = request.acState,
                    fuelLiters = request.estimatedFuelLiters,
                    carpoolRiders = request.carpoolRiders,
                    carpoolFare = request.carpoolFare,
                    notes = request.notes
                )
                if (saved != null) {
                    maintenanceRepository.setCurrentOdometerKm(request.endOdometerKm)
                    triggerImmediateBackup()
                    _mergeNotice.value = "Created trip '${request.title}' (+${String.format(java.util.Locale.US, "%.1f", request.distanceKm)} km). Gap successfully filled."
                } else {
                    _mergeNotice.value = "Failed to create manual trip."
                }
            } catch (e: Exception) {
                _mergeNotice.value = "Manual trip creation failed: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private val _importStatusMessage = MutableStateFlow<String?>(null)
    val importStatusMessage: StateFlow<String?> = _importStatusMessage.asStateFlow()

    private val _isImporting = MutableStateFlow(false)
    val isImporting: StateFlow<Boolean> = _isImporting.asStateFlow()

    fun clearImportStatusMessage() {
        _importStatusMessage.value = null
    }

    fun importZipUris(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _isImporting.value = true
            try {
                val results = recordingManager.importZipFiles(uris)
                val successCount = results.count { it.success }
                val failCount = results.size - successCount
                if (failCount == 0) {
                    _importStatusMessage.value = "Successfully imported $successCount trip log(s)."
                } else {
                    _importStatusMessage.value = "Imported $successCount of ${results.size} trip(s). $failCount failed."
                }
            } catch (e: Exception) {
                _importStatusMessage.value = "Import error: ${e.localizedMessage ?: e.message}"
            } finally {
                _isImporting.value = false
            }
        }
    }

    fun setPollingSpeedMode(mode: PollingSpeedMode) {
        settingsRepository.setPollingMode(mode)
    }

    fun togglePid(pidId: String) {
        settingsRepository.togglePidEnabled(pidId)
    }

    fun savePid(pidDef: PidDefinition) {
        val current = settingsRepository.pidDefinitions.value.toMutableList()
        val index = current.indexOfFirst { it.id == pidDef.id }
        if (index >= 0) {
            current[index] = pidDef
        } else {
            current.add(pidDef)
        }
        settingsRepository.savePidDefinitions(current)
    }

    fun deletePid(pidId: String) {
        val current = settingsRepository.pidDefinitions.value.filterNot { it.id == pidId }
        settingsRepository.savePidDefinitions(current)
    }

    fun resetPidDefaults() {
        settingsRepository.resetPidDefaults()
    }

    fun sendManualCommand(command: String) {
        val transport = activeTransport
        if (transport == null || !transport.isConnected) {
            _manualCommandError.value = "Not connected to adapter"
            _manualCommandOutput.value = null
            return
        }

        viewModelScope.launch {
            val validation = SafetyValidator.validateCommand(command)
            if (validation is ValidationResult.Rejected) {
                _manualCommandError.value = "SAFETY BLOCK: ${validation.reason}"
                _manualCommandOutput.value = null
                return@launch
            }

            _manualCommandError.value = null
            val resp = transport.sendCommand(command, timeoutMs = 2500L)
            _manualCommandOutput.value = resp.rawText.ifBlank { resp.lines.joinToString("\n") }
        }
    }

    private val _adapterBenchmarkReport = MutableStateFlow<com.example.discovery.AdapterBenchmarkReport?>(null)
    val adapterBenchmarkReport: StateFlow<com.example.discovery.AdapterBenchmarkReport?> = _adapterBenchmarkReport

    private val _isBenchmarkingAdapter = MutableStateFlow(false)
    val isBenchmarkingAdapter: StateFlow<Boolean> = _isBenchmarkingAdapter

    fun runAdapterBenchmark() {
        val transport = activeTransport
        if (transport == null || !transport.isConnected) {
            _manualCommandError.value = "Connect to an OBD adapter before running hardware benchmark"
            return
        }

        viewModelScope.launch {
            _isBenchmarkingAdapter.value = true
            _manualCommandError.value = null
            try {
                val report = com.example.discovery.AdapterCapabilityProfiler.runBenchmark(transport)
                _adapterBenchmarkReport.value = report
            } catch (e: Exception) {
                _manualCommandError.value = "Benchmark failed: ${e.message}"
            } finally {
                _isBenchmarkingAdapter.value = false
            }
        }
    }

    fun clearRawLog() {
        rawLogManager.clear()
    }

    fun getAllRawLogText(): String {
        return rawLogManager.getAllAsText()
    }

    /**
     * Reverse engineering byte-level statistics for a specific PID
     */
    fun getByteStatisticsForPid(pidId: String): List<BytePositionStats> {
        val history = pidRawHistory.value[pidId] ?: emptyList()
        val byteLists = history.mapNotNull { tx ->
            if (tx.rawPayload.isNotBlank() && tx.rawPayload.length % 2 == 0) {
                tx.rawPayload.chunked(2).mapNotNull { it.toIntOrNull(16) }
            } else null
        }
        return PidDecoder.analyzeBytePositions(byteLists)
    }

    fun get16BitWordStatisticsForPid(pidId: String): List<String> {
        val history = pidRawHistory.value[pidId] ?: emptyList()
        val byteLists = history.mapNotNull { tx ->
            if (tx.rawPayload.isNotBlank() && tx.rawPayload.length % 2 == 0) {
                tx.rawPayload.chunked(2).mapNotNull { it.toIntOrNull(16) }
            } else null
        }
        return PidDecoder.analyze16BitWords(byteLists)
    }

    // AI Doctor State and Methods
    private val _aiChatHistory = MutableStateFlow<List<com.example.model.ChatMessage>>(listOf(
        com.example.model.ChatMessage(
            sender = com.example.model.MessageSender.CAR_DOCTOR,
            text = "Hello! I am your AI Car Doctor. Ask me anything regarding your engine telemetry, coolant thresholds, boost pressure, or diagnostic codes."
        )
    ))
    val aiChatHistory: StateFlow<List<com.example.model.ChatMessage>> = _aiChatHistory.asStateFlow()

    // FIX P0-3 + AI-not-configured UX: Resilient provider chain.
    //  1) Try FirebaseAiDoctorProvider (Gemini API) - works when GEMINI_API_KEY is set
    //     in BuildConfig and the user has configured a valid key.
    //  2) Fall back to RuleBasedChatProvider - uses the on-device RuleBasedAnalysisEngine
    //     over the user's recorded trip data. Works for ALL users out of the box, no
    //     API key required, no internet required. Provides full conversational vehicle
    //     diagnostics by mapping free-form queries to subsystem analyses.
    //  3) Final safety net: StubAiDoctorProvider (only reached if both above fail).
    //
    // This fixes the "AI provider is not configured. A valid GEMINI_API_KEY is required"
    // wall that previously greeted every user without a paid Gemini key. The Rule-Based
    // provider is fully featured enough to replace the cloud model for routine diagnostics.
    private val aiProvider: com.example.ai.AiDoctorProvider by lazy {
        runCatching { com.example.ai.FirebaseAiDoctorProvider() }
            .getOrElse {
                runCatching { com.example.ai.RuleBasedChatProvider(recordingManager.tripRepository) }
                    .getOrElse { com.example.ai.StubAiDoctorProvider() }
            }
    }

    fun sendAiMessage(query: String) {
        val userMsg = com.example.model.ChatMessage(sender = com.example.model.MessageSender.USER, text = query)
        val loadingMsg = com.example.model.ChatMessage(sender = com.example.model.MessageSender.CAR_DOCTOR, text = "Analyzing...")
        _aiChatHistory.value = _aiChatHistory.value + userMsg + loadingMsg

        viewModelScope.launch {
            val context = buildDiagnosticContext()
            
            // Map history to AiMessage format
            val historyForAi = _aiChatHistory.value
                .dropLast(1) // Remove the "Analyzing..." message
                .map {
                    com.example.ai.AiMessage(
                        role = if (it.sender == com.example.model.MessageSender.USER) "user" else "model",
                        text = it.text
                    )
                }

            val request = com.example.ai.AiDoctorRequest(
                context = context,
                chatHistory = historyForAi,
                latestQuery = query
            )

            val response = aiProvider.analyze(request)
            
            // Replace the loading message with the actual response
            _aiChatHistory.value = _aiChatHistory.value.dropLast(1) + com.example.model.ChatMessage(
                sender = com.example.model.MessageSender.CAR_DOCTOR,
                text = response.responseText,
                isEcuFact = response.isEcuFact
            )
        }
    }

    private suspend fun buildDiagnosticContext(): com.example.ai.VehicleDiagnosticContext {
        val dtcRecords = try {
            recordingManager.tripRepository.dtcRecordsFlow.firstOrNull() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        val dtcString = if (dtcRecords.isEmpty()) "No active DTCs were detected by the application." 
            else dtcRecords.joinToString("\n") { "${it.code}: ${it.description} (${it.status})" }

        val verificationState = protocolVerificationResult.value?.health?.name ?: "Not verified"
        
        return com.example.ai.VehicleDiagnosticContext(
            vehicleName = vehicleName.value,
            vin = vehicleVin.value ?: "UNAVAILABLE",
            connectionStatus = connectionState.value.name,
            adapterName = adapterFirmware.value ?: "UNAVAILABLE",
            protocol = selectedCanProtocol.value.displayName,
            verificationState = verificationState,
            ecuResponses = protocolVerificationResult.value?.successCount?.toLong() ?: 0L,
            canErrors = protocolVerificationResult.value?.canErrorCount?.toLong() ?: 0L,
            timeouts = protocolVerificationResult.value?.timeoutCount?.toLong() ?: 0L,
            liveData = liveDecodedMap.value,
            dtcs = dtcString,
            appVersion = com.example.BuildConfig.VERSION_NAME,
            buildNumber = com.example.BuildConfig.VERSION_CODE,
            gitCommit = com.example.BuildConfig.GIT_COMMIT
        )
    }
}
