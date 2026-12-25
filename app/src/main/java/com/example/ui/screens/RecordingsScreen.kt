package com.example.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import com.example.analysis.DailyTripCostAggregator
import com.example.analysis.FuelBrandTagger
import com.example.data.SavedRecording
import com.example.data.db.StorageStats
import com.example.ui.components.DayCostGroupCard
import com.example.ui.components.FuelBrandBadge
import com.example.ui.components.FuelTagSelectorDialog
import com.example.ui.components.MonthlyPriceCard
import com.example.ui.screens.CarpoolDialog
import com.example.ui.theme.*
import com.example.ui.viewmodel.MainViewModel
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

@Composable
fun RecordingsScreen(
    viewModel: MainViewModel,
    onNavigateToTripDetail: (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val allSavedRecordings by viewModel.savedRecordings.collectAsState()
    val tripRows by viewModel.recordingManager.tripRepository.allTripsIncludingChildrenFlow.collectAsState(initial = emptyList())
    val hiddenIds = remember(tripRows) { tripRows.filter { it.mergedIntoId != null }.map { it.id }.toSet() }
    val savedRecordings = remember(allSavedRecordings, hiddenIds) { allSavedRecordings.filter { it.metadata.sessionId !in hiddenIds } }
    val deletedTrips = remember(tripRows) {
        tripRows.mapNotNull { t -> com.example.data.DeletedTrips.deletedAt(t.mergedIntoId)?.let { t to it } }.sortedByDescending { it.second }
    }
    val childrenByParent = remember(tripRows) {
        tripRows.filter { it.mergedIntoId != null && com.example.data.DeletedTrips.deletedAt(it.mergedIntoId) == null }.groupBy { it.mergedIntoId }
    }
    var showDeleted by remember { mutableStateOf(false) }
    var deleteForGood by remember { mutableStateOf<com.example.data.db.entities.TripEntity?>(null) }
    val isRecording by viewModel.isRecording.collectAsState()
    val isImporting by viewModel.isImporting.collectAsState()
    val importStatusMessage by viewModel.importStatusMessage.collectAsState()
    val tripRepo = viewModel.recordingManager.tripRepository

    // Unsaved raw-log recovery (owner 2026-09-15): drives killed before STOP could
    // finalize them never reached Room, but their raw OBD log was flushed to disk line
    // by line, so they can still be rebuilt here — no PC, no adb, no re-recording.
    val unsavedRawLogs by viewModel.unsavedRawLogs.collectAsState()
    val isRecovering by viewModel.isRecovering.collectAsState()
    val recoveryNotice by viewModel.recoveryNotice.collectAsState()
    val isMerging by viewModel.isMerging.collectAsState()
    val mergeNotice by viewModel.mergeNotice.collectAsState()
    LaunchedEffect(Unit) { viewModel.refreshUnsavedRawLogs() }

    var renamingRecording by remember { mutableStateOf<SavedRecording?>(null) }
    var deletingRecording by remember { mutableStateOf<SavedRecording?>(null) }
    // Result per separate trip of the possible-duplicates list; null value = check running.
    var legChecks by remember(savedRecordings) { mutableStateOf(mapOf<String, com.example.data.MergedLegVerifier.Result?>()) }
    var storageStats by remember { mutableStateOf<StorageStats?>(null) }
    var showStorageDialog by remember { mutableStateOf(false) }

    // Merge selection (owner 2026-09-21: "there is no option make two trips to merge")
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    val selectionMode = selectedIds.isNotEmpty()

    LaunchedEffect(mergeNotice) {
        mergeNotice?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            viewModel.clearMergeNotice()
            selectedIds = emptySet()
        }
    }

    // SAF Open Multiple Documents Launcher
    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.importZipUris(uris)
        }
    }

    LaunchedEffect(savedRecordings) {
        storageStats = tripRepo.getStorageStats()
    }

    // Cross-trip trends (rpm / speed / load / torque / idle-vs-model) computed from the
    // stored Room telemetry samples, falling back to disk files when Room is empty.
    var trendWindowLimit by remember { mutableStateOf(0) } // 0 = All Trips
    var trends by remember { mutableStateOf<List<com.example.analysis.TripTrendPoint>>(emptyList()) }
    var loadTrends by remember { mutableStateOf(false) }
    LaunchedEffect(savedRecordings.size, trendWindowLimit, loadTrends) {
        if (loadTrends) trends = runCatching { viewModel.computeTripTrends(trendWindowLimit) }.getOrDefault(emptyList())
    }

    // Monthly Price Card & Day-Wise Grouping Aggregator (owner request 2026-09-30)
    val carpoolTick by viewModel.carpoolRepository.changeTick.collectAsState()
    val fuelTick by viewModel.fuelLogRepository.changeTick.collectAsState()
    val fuelTagTick by viewModel.fuelTagChangeTick.collectAsState()
    val fuelLogs = remember(fuelTick) { viewModel.fuelLogRepository.entries() }
    val bunkRecords = remember(fuelTick) { com.example.data.BunkNozzleStore.getAll(context) }
    val fuelTagsById = remember(allSavedRecordings, fuelLogs, bunkRecords, fuelTagTick) {
        allSavedRecordings.associate { rec ->
            val id = rec.metadata.sessionId
            val start = com.example.data.RecordTime.parseMillis(rec.metadata.startTimeUtc) ?: rec.jsonFile.lastModified()
            id to FuelBrandTagger.resolveFuelTag(start, com.example.data.TripUserOverrideStore.get(context, id), fuelLogs, bunkRecords)
        }
    }
    var aggregationResult by remember { mutableStateOf<DailyTripCostAggregator.AggregationResult?>(null) }
    var selectedMonthIndex by remember { mutableStateOf(0) }
    var viewAllMonths by remember { mutableStateOf(false) }
    var carpoolTargetTrip by remember { mutableStateOf<DailyTripCostAggregator.DayTripItem?>(null) }
    var fuelTagTargetTrip by remember { mutableStateOf<Pair<String, FuelBrandTagger.FuelTagInfo>?>(null) }
    var showFillGapDialog by remember { mutableStateOf(false) }
    var gapToFill by remember { mutableStateOf<DailyTripCostAggregator.DayTripItem?>(null) }
    var auditGap by remember { mutableStateOf<com.example.analysis.TripHistoryAudit.Gap?>(null) }
    var audit by remember { mutableStateOf<Map<String, com.example.analysis.TripHistoryAudit.Finding>>(emptyMap()) }
    var auditTrips by remember { mutableStateOf<Map<String, com.example.analysis.TripHistoryAudit.Trip>>(emptyMap()) }
    var showDuplicateMatches by remember { mutableStateOf(true) }
    var showRetainedOriginals by remember { mutableStateOf(false) }
    var auditStatus by remember { mutableStateOf("Checking all recorded trips…") }
    var archiveCandidate by remember { mutableStateOf<Pair<String, String>?>(null) }
    var confirmOverlapMerge by remember { mutableStateOf(false) }
    var restoreCandidate by remember { mutableStateOf<Pair<String, String>?>(null) }
    LaunchedEffect(savedRecordings, tripRows) {
        audit = emptyMap()
        auditTrips = emptyMap()
        auditStatus = "Checking all recorded trips…"
        try {
            val result = viewModel.auditTripHistory { checked, total ->
                auditStatus = "Checking trips $checked / $total…"
            }
            audit = result.findings
            auditTrips = result.trips
            auditStatus = "History checked: ${audit.values.count { it.gap != null }} possible odometer gaps, ${audit.values.count { it.possibleMergedParent != null }} separate trips possibly included in merged runs. ${result.missingEndpoints} trips lack odometer readings" +
                (if (result.unreadableSources > 0) " (${result.unreadableSources} unreadable sources)" else "") + "."
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            audit = emptyMap()
            auditTrips = emptyMap()
            auditStatus = "History check incomplete: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    val journeyGroups = remember(savedRecordings, audit) {
        val chronological = savedRecordings.sortedBy {
            com.example.data.RecordTime.parseMillis(it.metadata.startTimeUtc) ?: it.jsonFile.lastModified()
        }.map { it.metadata.sessionId }
        com.example.analysis.TripHistoryAudit.journeys(chronological, audit)
    }
    val groupByMember = remember(journeyGroups) {
        journeyGroups.values.flatMap { group -> group.map { it to group } }.toMap()
    }

    LaunchedEffect(savedRecordings, tripRows, carpoolTick, fuelTick, fuelTagTick) {
        val res = runCatching { viewModel.loadDayWiseAggregation() }.getOrNull()
        aggregationResult = res
        if (res != null) {
            val months = res.allMonthSummaries
            val idxWithTrips = months.indexOfFirst { it.totalTrips > 0 }
            if (idxWithTrips >= 0 && (selectedMonthIndex >= months.size || months.getOrNull(selectedMonthIndex)?.totalTrips == 0)) {
                selectedMonthIndex = idxWithTrips
            }
        }
    }

    // Sync status — OneDrive-style (owner 2026-09-21)
    val lastBackupMs by viewModel.settingsRepository.lastBackupTimestamp.collectAsState()

    LaunchedEffect(importStatusMessage) {
        importStatusMessage?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            viewModel.clearImportStatusMessage()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(16.dp)
            .testTag("recordings_screen")
    ) {
        // Top Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("btn_recordings_back")) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                }
                Spacer(modifier = Modifier.width(6.dp))
                Column {
                    Text(
                        text = "Trips & Recordings (${savedRecordings.size})",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Persistent Room Database & Diagnostic Files",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        gapToFill = null
                        auditGap = null
                        showFillGapDialog = true
                    },
                    modifier = Modifier.testTag("btn_add_manual_trip")
                ) {
                    Icon(Icons.Default.AddRoad, contentDescription = "Fill Missing Trip", tint = NeonEmerald)
                }
                IconButton(
                    onClick = {
                        zipPickerLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                    },
                    modifier = Modifier.testTag("btn_import_zip")
                ) {
                    Icon(Icons.Default.FileDownload, contentDescription = "Import ZIP", tint = CyberCyan)
                }
                IconButton(onClick = { showStorageDialog = true }) {
                    Icon(Icons.Default.Storage, contentDescription = "Storage", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Merge banner — appears when selection mode is active
        if (selectionMode) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = CyberCyan.copy(alpha = 0.14f)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.CallMerge, contentDescription = null, tint = CyberCyan, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "${selectedIds.size} trip(s) selected — tap to toggle, long-press any card to start. Merge stitches them by wall time into ONE trip (your 31 km fragments become one).",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        val times = tripRows.filter { it.id in selectedIds }.map { it.startTimestamp to (it.endTimestamp ?: it.startTimestamp) }
                        if (tripsOverlapInTime(times)) confirmOverlapMerge = true else viewModel.mergeRecordings(selectedIds.toList())
                    },
                    enabled = selectedIds.size >= 2 && !isMerging,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = NeonEmerald)
                ) {
                    if (isMerging) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.Black)
                        Spacer(Modifier.width(6.dp))
                        Text("Merging…", color = Color.Black, fontWeight = FontWeight.Bold)
                    } else {
                        Icon(Icons.Default.CallMerge, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Merge into ONE trip", color = Color.Black, fontWeight = FontWeight.Bold)
                    }
                }
                OutlinedButton(
                    onClick = { selectedIds = emptySet() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Cancel selection")
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        // Import & Storage Actions Banner
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Security, contentDescription = null, tint = NeonEmerald, modifier = Modifier.size(18.dp))
                    Text(
                        text = "Policy: Persist Until User Deletes",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Button(
                    onClick = {
                        zipPickerLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                    },
                    modifier = Modifier.height(34.dp).testTag("btn_import_logs_zip"),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = CyberCyanDark),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    enabled = !isImporting
                ) {
                    if (isImporting) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Importing...", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    } else {
                        Icon(Icons.Default.FileDownload, contentDescription = null, modifier = Modifier.size(15.dp), tint = Color.White)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Import ZIP", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }
            }
        }

        // ── Recovery banner: unsaved raw-log sessions still on this phone ──────────
        if (unsavedRawLogs.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                modifier = Modifier.fillMaxWidth().testTag("recovery_banner"),
                shape = RoundedCornerShape(12.dp),
                color = ElectricAmber.copy(alpha = 0.14f)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(
                                Icons.Default.SettingsBackupRestore,
                                contentDescription = null,
                                tint = ElectricAmber,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${unsavedRawLogs.size} unsaved log session(s) found",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Button(
                            onClick = { viewModel.forceRecoverAllNow() },
                            modifier = Modifier.height(28.dp),
                            shape = RoundedCornerShape(6.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = ElectricAmber),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("Recover All", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Recovery now runs BY ITSELF when the app or its keep-alive service " +
                            "starts, so a killed drive is normally rebuilt before you ever reach " +
                            "this screen. Anything listed here still needs a tap: its journal was " +
                            "unreadable, or it was recorded by an older build. Every OBD line stayed " +
                            "on disk, and Recover rebuilds the full trip — fuel, trends and X-ray.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    unsavedRawLogs.forEach { logFile ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "session " +
                                        (com.example.analysis.RawLogRecovery.sessionIdOf(logFile.name) ?: logFile.name),
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = com.example.data.RecordTime.format("yyyy-MM-dd HH:mm", logFile.lastModified()) +
                                        " · ${logFile.length() / 1024} KB raw log",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            // Never a dead grey disabled button (owner 2026-09-16: the
                            // greyed spinner read as "UI stuck"). Stays amber and says
                            // what it is doing; re-entry is guarded in the ViewModel.
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Button(
                                    onClick = { viewModel.recoverRawLog(logFile) },
                                    modifier = Modifier.height(30.dp).testTag("btn_recover_raw_log"),
                                    shape = RoundedCornerShape(8.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = ElectricAmber),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                ) {
                                    if (isRecovering) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            color = Color.Black,
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Recovering…", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                                    } else {
                                        Text("Recover", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                                    }
                                }
                                Spacer(Modifier.width(4.dp))
                                IconButton(
                                    onClick = { viewModel.dismissRawLog(logFile) },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "Dismiss",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                    recoveryNotice?.let {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            it,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = ElectricAmber
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        val agg = aggregationResult
        val months = agg?.allMonthSummaries ?: emptyList()
        val activeMonth = months.getOrNull(selectedMonthIndex) ?: agg?.currentMonthSummary
        val savedRecordingsMap = remember(savedRecordings) {
            savedRecordings.associateBy { it.metadata.sessionId }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(top = 10.dp, bottom = 96.dp)
        ) {
            item(key = "history_audit_status") {
                Text(auditStatus, color = TextSecondaryDark, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 4.dp))
            }
            val duplicateGroups = audit.entries.filter { it.value.possibleMergedParent != null }
                .groupBy { it.value.possibleMergedParent!! }
                .entries.sortedByDescending { auditTrips[it.key]?.startMs ?: 0L }
            if (duplicateGroups.isNotEmpty()) {
                item(key = "duplicate_review_heading") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                        TextButton(onClick = { showDuplicateMatches = !showDuplicateMatches }) {
                            Text((if (showDuplicateMatches) "Hide" else "Show") + " possible merged duplicates (${duplicateGroups.sumOf { it.value.size }})", fontWeight = FontWeight.Bold, color = ElectricAmber)
                        }
                        Text("Matching time and odometer ranges suggest overlap, not proof the data is identical. Both may be counted until you review and archive a leg.", color = TextSecondaryDark, fontSize = 11.sp)
                    }
                }
                if (showDuplicateMatches) {
                    items(duplicateGroups, key = { "duplicate_parent_${it.key}" }) { group ->
                        val parent = savedRecordingsMap[group.key]
                        val parentAudit = auditTrips[group.key]
                        if (parent != null && parentAudit != null) {
                            Card(colors = CardDefaults.cardColors(containerColor = ElectricAmber.copy(alpha = 0.10f))) {
                                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Possible merged duplicates", color = ElectricAmber, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                    Text("Merged: ${parent.metadata.sessionName} · ${parent.metadata.sessionId}", color = TextPrimaryDark, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                    Text("Time: ${com.example.data.RecordTime.dateTime(parent.metadata.startTimeUtc)} → ${com.example.data.RecordTime.dateTime(parent.metadata.endTimeUtc)} IST", color = TextSecondaryDark, fontSize = 11.sp)
                                    Text("ODO: ${formatAuditOdo(parentAudit.startOdo)} → ${formatAuditOdo(parentAudit.endOdo)} km", color = TextSecondaryDark, fontSize = 11.sp)
                                    TextButton(onClick = { onNavigateToTripDetail(group.key) }) { Text("Open merged trip") }
                                    group.value.sortedBy { auditTrips[it.key]?.startMs ?: 0L }.forEach { candidate ->
                                        val leg = savedRecordingsMap[candidate.key]
                                        val legAudit = auditTrips[candidate.key]
                                        if (leg != null && legAudit != null) {
                                            HorizontalDivider(color = TextSecondaryDark.copy(alpha = 0.25f))
                                            Text("Separate: ${leg.metadata.sessionName} · ${leg.metadata.sessionId}", color = TextPrimaryDark, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                            Text("Time: ${com.example.data.RecordTime.dateTime(leg.metadata.startTimeUtc)} → ${com.example.data.RecordTime.dateTime(leg.metadata.endTimeUtc)} IST", color = TextSecondaryDark, fontSize = 11.sp)
                                            Text("ODO: ${formatAuditOdo(legAudit.startOdo)} → ${formatAuditOdo(legAudit.endOdo)} km", color = TextSecondaryDark, fontSize = 11.sp)
                                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                TextButton(onClick = { onNavigateToTripDetail(candidate.key) }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("Open", fontSize = 12.sp) }
                                                TextButton(onClick = { archiveCandidate = candidate.key to group.key }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("Archive", fontSize = 12.sp) }
                                                TextButton(
                                                    enabled = !(candidate.key in legChecks && legChecks[candidate.key] == null),
                                                    onClick = {
                                                        legChecks = legChecks + (candidate.key to null)
                                                        coroutineScope.launch {
                                                            val result = viewModel.checkMergedLeg(group.key, candidate.key)
                                                            legChecks = legChecks + (candidate.key to result)
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 4.dp)
                                                ) { Text("Check data", fontSize = 12.sp) }
                                                // Only after every reading was found in the merged trip.
                                                if (legChecks[candidate.key]?.allReadingsInMerged == true) {
                                                    TextButton(onClick = { deletingRecording = leg }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("Delete", color = WarningRed, fontSize = 12.sp) }
                                                }
                                            }
                                            if (candidate.key in legChecks) {
                                                val check = legChecks[candidate.key]
                                                Text(mergedLegCheckText(check), color = if (check?.allReadingsInMerged == true) NeonEmerald else if (check == null) TextSecondaryDark else WarningRed, fontSize = 11.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (childrenByParent.isNotEmpty()) {
                item(key = "retained_originals") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                        TextButton(onClick = { showRetainedOriginals = !showRetainedOriginals }) {
                            Text((if (showRetainedOriginals) "Hide" else "Show") + " retained original trips (${childrenByParent.values.sumOf { it.size }})", color = CyberCyan)
                        }
                        Text("Retained originals are hidden from the main history and totals; their files remain on the phone.", color = TextSecondaryDark, fontSize = 11.sp)
                        if (showRetainedOriginals) {
                            childrenByParent.forEach { (parentId, children) ->
                                val parentName = tripRows.firstOrNull { it.id == parentId }?.title ?: parentId.orEmpty()
                                Text("Merged: $parentName", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TextPrimaryDark, modifier = Modifier.padding(top = 8.dp))
                                children.forEach { child ->
                                    Text("${child.title} · ${com.example.data.RecordTime.dateTime(child.startTimeUtc)} · ${child.id}", fontSize = 11.sp, color = TextSecondaryDark)
                                    Row {
                                        TextButton(onClick = { onNavigateToTripDetail(child.id) }) { Text("Open") }
                                        if (parentId != null) TextButton(onClick = { restoreCandidate = parentId to child.id }) { Text("Restore separate trip") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (deletedTrips.isNotEmpty()) {
                item(key = "deleted_trips") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                        TextButton(onClick = { showDeleted = !showDeleted }) {
                            Text((if (showDeleted) "Hide" else "Show") + " recently deleted trips (${deletedTrips.size})", color = CyberCyan)
                        }
                        if (showDeleted) deletedTrips.forEach { (trip, deletedMs) ->
                            Text(
                                "${trip.title} \u00B7 ${com.example.data.RecordTime.dateTime(trip.startTimeUtc)} \u00B7 " +
                                    "removed for good in ${com.example.data.DeletedTrips.daysLeft(deletedMs, System.currentTimeMillis())} days",
                                fontSize = 11.sp, color = TextSecondaryDark
                            )
                            Row {
                                TextButton(onClick = { viewModel.restoreDeletedTrip(trip.id) }) { Text("Restore") }
                                TextButton(onClick = { deleteForGood = trip }) { Text("Delete for good", color = WarningRed) }
                            }
                        }
                    }
                }
            }
            val flaggedGaps = audit.entries.filter { it.value.gap != null }.sortedByDescending { it.value.gap!!.beforeMs }
            items(flaggedGaps, key = { "odo_gap_${it.key}" }) { finding ->
                val gap = finding.value.gap!!
                Card(colors = CardDefaults.cardColors(containerColor = WarningRed.copy(alpha = 0.12f))) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text("Possible missing drive: ${String.format(Locale.US, "%,.1f", gap.fromOdo)} → ${String.format(Locale.US, "%,.1f", gap.toOdo)} km (Δ +${String.format(Locale.US, "%.1f", gap.toOdo - gap.fromOdo)} km)", color = WarningRed, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        Text("Odometer changed between recordings. Review before creating a trip.", color = TextSecondaryDark, fontSize = 11.sp)
                        TextButton(onClick = { auditGap = gap; showFillGapDialog = true }) { Text("Review / fill missing trip") }
                    }
                }
            }
            if (activeMonth != null) {
                item(key = "monthly_price_card") {
                    MonthlyPriceCard(
                        monthSummary = activeMonth,
                        availableMonths = months,
                        selectedMonthIndex = selectedMonthIndex,
                        onPreviousMonth = { if (selectedMonthIndex > 0) selectedMonthIndex-- },
                        onNextMonth = { if (selectedMonthIndex < months.size - 1) selectedMonthIndex++ },
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                }

                if (savedRecordings.isNotEmpty()) {
                    item(key = "month_filter_tabs") {
                        LazyRow(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            item(key = "tab_all_days") {
                                FilterChip(
                                    selected = viewAllMonths,
                                    onClick = { viewAllMonths = true },
                                    label = {
                                        Text(
                                            text = "All Days (${savedRecordings.size})",
                                            fontSize = 12.sp,
                                            fontWeight = if (viewAllMonths) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = CyberCyan.copy(alpha = 0.2f),
                                        selectedLabelColor = CyberCyan
                                    )
                                )
                            }

                            itemsIndexed(months, key = { _, m -> "tab_month_${m.monthKey}" }) { idx, m ->
                                FilterChip(
                                    selected = !viewAllMonths && selectedMonthIndex == idx,
                                    onClick = {
                                        selectedMonthIndex = idx
                                        viewAllMonths = false
                                    },
                                    label = {
                                        Text(
                                            text = "${m.displayMonth} (${m.totalTrips})",
                                            fontSize = 12.sp,
                                            fontWeight = if (!viewAllMonths && selectedMonthIndex == idx) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = CyberCyan.copy(alpha = 0.2f),
                                        selectedLabelColor = CyberCyan
                                    )
                                )
                            }
                        }
                    }
                }
            }

            if (savedRecordings.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(48.dp))
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "No saved recording runs yet.\nStart a diagnostic recording from Dashboard or import existing ZIP log bundles.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            OutlinedButton(
                                onClick = {
                                    zipPickerLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                                },
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Icon(Icons.Default.FileDownload, contentDescription = null, tint = CyberCyan, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Select .ZIP File to Import", color = CyberCyan)
                            }
                        }
                    }
                }
            } else {
                val dayGroupsToShow = if (viewAllMonths) {
                    agg?.dayGroups ?: emptyList()
                } else {
                    agg?.dayGroups?.filter { it.dateKey.startsWith(activeMonth?.monthKey ?: "") } ?: emptyList()
                }

                // A journey can cross midnight or a month boundary. Choose the earliest leg
                // present in the active filter as its representative; every other leg stays
                // accessible inside that card and no files or Room rows are combined.
                val idsInView = if (dayGroupsToShow.isEmpty()) savedRecordings.map { it.metadata.sessionId }.toSet()
                    else dayGroupsToShow.flatMap { day -> day.trips.map { it.tripId } }.toSet()
                val representative = journeyGroups.values.flatMap { group ->
                    val shown = group.filter { it in idsInView }
                    val anchor = shown.firstOrNull()
                    shown.map { it to anchor }
                }.toMap()

                val monthFuelLogs = activeMonth?.fuelLogs ?: emptyList()
                val monthCarpools = activeMonth?.carpoolLogs ?: emptyList()

                if (monthFuelLogs.isNotEmpty() || monthCarpools.isNotEmpty()) {
                    item(key = "month_fuel_ledger_card") {
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.15f))
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Default.LocalGasStation, contentDescription = null, tint = ElectricAmber, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = "${activeMonth?.displayMonth} Fuel Fill-Ups (${monthFuelLogs.size})",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = TextPrimaryDark
                                        )
                                    }
                                    Text(
                                        text = "₹${String.format(Locale.US, "%.0f", activeMonth?.totalRefuelSpend ?: 0.0)}",
                                        fontWeight = FontWeight.Bold,
                                        color = ElectricAmber,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 13.sp
                                    )
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.15f))

                                monthFuelLogs.forEach { log ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column {
                                            Text(
                                                text = com.example.data.RecordTime.format("d MMM yyyy", log.idMs) +
                                                    if (log.station.isNotBlank()) " · ${log.station}" else "",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = TextPrimaryDark
                                            )
                                            Text(
                                                text = "${String.format(Locale.US, "%.1f L", log.liters)} @ ₹${String.format(Locale.US, "%.1f", log.pricePerL)}/L (${log.grade})" +
                                                    (log.odometerKm?.let { " · ODO: ${String.format(Locale.US, "%,.0f km", it)}" } ?: ""),
                                                fontSize = 11.sp,
                                                color = TextSecondaryDark,
                                                fontFamily = FontFamily.Monospace
                                            )
                                        }

                                        Text(
                                            text = "₹${String.format(Locale.US, "%.0f", log.totalCost)}",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = TextPrimaryDark,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }

                                if (monthCarpools.isNotEmpty()) {
                                    Spacer(Modifier.height(4.dp))
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.15f))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(Icons.Default.Groups, contentDescription = null, tint = NeonEmerald, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = "Carpool Rides (${monthCarpools.size})",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = NeonEmerald
                                            )
                                        }
                                        Text(
                                            text = "+₹${String.format(Locale.US, "%.0f", activeMonth?.totalCarpoolEarned ?: 0.0)}",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = NeonEmerald,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (dayGroupsToShow.isNotEmpty()) {
                    dayGroupsToShow.forEach { dayGroup ->
                        item(key = "day_header_${dayGroup.dateKey}") {
                            DayCostGroupCard(dayGroup = dayGroup)
                        }

                        items(dayGroup.trips, key = { it.tripId }) { tripItem ->
                            val rec = savedRecordingsMap[tripItem.tripId]
                            if (rec != null && (selectionMode || representative[rec.metadata.sessionId] == rec.metadata.sessionId)) {
                                val isSelected = rec.metadata.sessionId in selectedIds
                                val dirMtime = rec.transactionCsvFile.parentFile?.lastModified()
                                val syncState = com.example.data.BackupSyncStatus.forTrip(
                                    lastBackupMs = lastBackupMs,
                                    endMs = null,
                                    startMs = com.example.data.RecordTime.parseMillis(rec.metadata.startTimeUtc),
                                    dirLastModifiedMs = dirMtime
                                )
                                Column {
                                    RecordingItemCard(
                                        recording = rec,
                                        tripItem = tripItem,
                                        resolvedFuelTag = fuelTagsById[rec.metadata.sessionId],
                                        auditFinding = audit[rec.metadata.sessionId],
                                        journeyLegs = if (selectionMode) emptyList() else groupByMember[rec.metadata.sessionId].orEmpty().filter { it != rec.metadata.sessionId }.mapNotNull { savedRecordingsMap[it] },
                                        journeyFindings = audit,
                                        onFillGap = { gap -> auditGap = gap; showFillGapDialog = true },
                                        onArchiveCandidate = { parent -> archiveCandidate = rec.metadata.sessionId to parent },
                                        children = childrenByParent[rec.metadata.sessionId].orEmpty(),
                                        onOpenChild = onNavigateToTripDetail,
                                        onRestoreChild = { child -> restoreCandidate = rec.metadata.sessionId to child },
                                        loadOdo = { viewModel.loadOdometerPoints(rec) },
                                        isSelected = isSelected,
                                        selectionMode = selectionMode,
                                        syncState = syncState,
                                        onClick = {
                                            if (selectionMode) {
                                                selectedIds = if (isSelected) selectedIds - rec.metadata.sessionId else selectedIds + rec.metadata.sessionId
                                            } else {
                                                onNavigateToTripDetail(rec.metadata.sessionId)
                                            }
                                        },
                                        onLongClick = {
                                            selectedIds = if (isSelected) selectedIds - rec.metadata.sessionId else selectedIds + rec.metadata.sessionId
                                        },
                                        onToggleSelect = {
                                            selectedIds = if (isSelected) selectedIds - rec.metadata.sessionId else selectedIds + rec.metadata.sessionId
                                        },
                                        onShareFile = { file, mimeType -> shareFile(context, file, mimeType) },
                                        onRecalculate = {
                                            coroutineScope.launch {
                                                val ok = viewModel.recalculateTripMetrics(rec.metadata.sessionId)
                                                aggregationResult = runCatching { viewModel.loadDayWiseAggregation() }.getOrNull()
                                                Toast.makeText(context, if (ok) "Recalculated metrics from disk transactions" else "Recalculation complete", Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                        onRename = { renamingRecording = rec },
                                        onDelete = { deletingRecording = rec },
                                        onAddOrEditCarpool = { carpoolTargetTrip = tripItem },
                                        onEditFuelTag = { fuelTagsById[rec.metadata.sessionId]?.let { fuelTagTargetTrip = rec.metadata.sessionId to it } }
                                    )
                                }
                            }
                        }
                    }
                } else if (savedRecordings.isNotEmpty()) {
                    // Fallback when dayGroups are empty for selected month or while aggregator is computing:
                    item(key = "no_trips_in_month_fallback_header") {
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (activeMonth != null && !viewAllMonths) "No trips in ${activeMonth.displayMonth} · Showing all ${savedRecordings.size} trips" else "All Recorded Trips (${savedRecordings.size})",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondaryDark,
                                    fontWeight = FontWeight.SemiBold
                                )
                                TextButton(onClick = { viewAllMonths = true }) {
                                    Text("View All", color = CyberCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }

                    items(savedRecordings.filter { selectionMode || representative[it.metadata.sessionId] == it.metadata.sessionId }, key = { it.metadata.sessionId }) { rec ->
                        val isSelected = rec.metadata.sessionId in selectedIds
                        val dirMtime = rec.transactionCsvFile.parentFile?.lastModified()
                        val syncState = com.example.data.BackupSyncStatus.forTrip(
                            lastBackupMs = lastBackupMs,
                            endMs = null,
                            startMs = com.example.data.RecordTime.parseMillis(rec.metadata.startTimeUtc),
                            dirLastModifiedMs = dirMtime
                        )
                        RecordingItemCard(
                            recording = rec,
                            tripItem = null,
                            resolvedFuelTag = fuelTagsById[rec.metadata.sessionId],
                            auditFinding = audit[rec.metadata.sessionId],
                            journeyLegs = if (selectionMode) emptyList() else groupByMember[rec.metadata.sessionId].orEmpty().filter { it != rec.metadata.sessionId }.mapNotNull { savedRecordingsMap[it] },
                            journeyFindings = audit,
                            onFillGap = { gap -> auditGap = gap; showFillGapDialog = true },
                            onArchiveCandidate = { parent -> archiveCandidate = rec.metadata.sessionId to parent },
                            children = childrenByParent[rec.metadata.sessionId].orEmpty(),
                            onOpenChild = onNavigateToTripDetail,
                            onRestoreChild = { child -> restoreCandidate = rec.metadata.sessionId to child },
                            loadOdo = { viewModel.loadOdometerPoints(rec) },
                            isSelected = isSelected,
                            selectionMode = selectionMode,
                            syncState = syncState,
                            onClick = {
                                if (selectionMode) {
                                    selectedIds = if (isSelected) selectedIds - rec.metadata.sessionId else selectedIds + rec.metadata.sessionId
                                } else {
                                    onNavigateToTripDetail(rec.metadata.sessionId)
                                }
                            },
                            onLongClick = {
                                selectedIds = if (isSelected) selectedIds - rec.metadata.sessionId else selectedIds + rec.metadata.sessionId
                            },
                            onToggleSelect = {
                                selectedIds = if (isSelected) selectedIds - rec.metadata.sessionId else selectedIds + rec.metadata.sessionId
                            },
                            onShareFile = { file, mimeType -> shareFile(context, file, mimeType) },
                            onRecalculate = {
                                coroutineScope.launch {
                                    val ok = viewModel.recalculateTripMetrics(rec.metadata.sessionId)
                                    aggregationResult = runCatching { viewModel.loadDayWiseAggregation() }.getOrNull()
                                    Toast.makeText(context, if (ok) "Recalculated metrics from disk transactions" else "Recalculation complete", Toast.LENGTH_SHORT).show()
                                }
                            },
                            onRename = { renamingRecording = rec },
                            onDelete = { deletingRecording = rec },
                            onAddOrEditCarpool = null,
                            onEditFuelTag = { fuelTagsById[rec.metadata.sessionId]?.let { fuelTagTargetTrip = rec.metadata.sessionId to it } }
                        )
                    }
                }

                item(key = "vehicle_trends_card") {
                // ---- Vehicle trends across recorded trips (owner-requested) ----
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "VEHICLE TRENDS (${trends.size} trips)",
                                color = CyberCyan, fontWeight = FontWeight.Bold, fontSize = 14.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                listOf(
                                    7 to "7",
                                    14 to "14",
                                    30 to "30",
                                    0 to "All (${savedRecordings.size})"
                                ).forEach { (limit, label) ->
                                    val isSelected = trendWindowLimit == limit
                                    Surface(
                                        modifier = Modifier.clickable { trendWindowLimit = limit; loadTrends = true },
                                        shape = RoundedCornerShape(6.dp),
                                        color = if (isSelected) CyberCyan.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        border = if (isSelected) BorderStroke(1.dp, CyberCyan) else null
                                    ) {
                                        Text(
                                            text = label,
                                            fontSize = 11.sp,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                            color = if (isSelected) CyberCyan else TextSecondaryDark,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                        if (!loadTrends) {
                            Text("Choose a range above to load trends. Disabled by default to reduce memory use.", color = TextSecondaryDark, fontSize = 12.sp)
                        } else if (trends.size >= 2) {
                            TrendRow("avg engine rpm", trends.mapNotNull { it.avgRpm }, "%.0f", NeonEmerald)
                            TrendRow("avg speed (km/h)", trends.mapNotNull { it.avgSpeedKmh }, "%.1f", CyberCyan)
                            TrendRow("avg engine load (%)", trends.mapNotNull { it.avgLoadPct }, "%.1f", ElectricAmber)
                            TrendRow("avg torque (Nm, from PID 0162)", trends.mapNotNull { it.avgTorqueNm }, "%.1f", NeonEmerald)
                            TrendRow("est. mech power (kW, 2π·N·T/60)", trends.mapNotNull { it.avgPowerKw }, "%.1f", ResearchPurple)
                            TrendRow("est. gear (most-used while moving)", trends.mapNotNull { it.modeGear?.toDouble() }, "%.0f", NeonEmerald)
                            trends.lastOrNull()?.takeIf { it.modeGear != null }?.let { t ->
                                Text(
                                    "latest trip: gears ${t.gearMin}–${t.gearMax}, mostly gear ${t.modeGear} (est. from rpm/speed ratio)",
                                    color = TextSecondaryDark, fontSize = 12.sp
                                )
                            }
                            val idlePts = trends.filter { it.idleActualLh != null }
                            if (idlePts.size >= 2) {
                                Text(
                                    "idle burn vs math model (model = %.2f L/h):".format(java.util.Locale.US, com.example.analysis.TripTrendAnalyzer.MODEL_IDLE_LH),
                                    color = TextSecondaryDark, fontSize = 12.sp
                                )
                                SimpleLineChart(
                                    idlePts.mapNotNull { it.idleActualLh }.map { it.toFloat() },
                                    Modifier.fillMaxWidth().height(56.dp),
                                    ElectricAmber
                                )
                                val f = idlePts.first()
                                val l = idlePts.last()
                                Text(
                                    "idle ${String.format(java.util.Locale.US, "%.2f", f.idleActualLh!!)} → ${String.format("%.2f", l.idleActualLh!!)} L/h " +
                                        "(model %.2f)".format(java.util.Locale.US, com.example.analysis.TripTrendAnalyzer.MODEL_IDLE_LH) +
                                        (l.idleExcessPct?.let { " · latest ${if (it >= 0) "+" else ""}${String.format(java.util.Locale.US, "%.0f", it)}% vs model" } ?: ""),
                                    color = if ((l.idleExcessPct ?: 0.0) > 25.0) WarningRed else TextSecondaryDark,
                                    fontSize = 12.sp
                                )
                            }
                        } else {
                            Text(
                                "Record at least 2 trips with OBD logging and the rpm / speed / load / torque " +
                                    "and idle-vs-model trend charts appear here.",
                                color = TextSecondaryDark, fontSize = 12.sp
                            )
                        }
                    }
                }
                }
            }
        }
    }

    // Storage Management Dialog
    if (showStorageDialog) {
        AlertDialog(
            onDismissRequest = { showStorageDialog = false },
            title = { Text("Diagnostic Storage & Retention") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("• Saved Trips: ${storageStats?.tripCount ?: 0}", fontSize = 14.sp)
                    Text("• Telemetry Samples: ${storageStats?.sampleCount ?: 0}", fontSize = 14.sp)
                    Text("• Raw Communication Frames: ${storageStats?.rawLogCount ?: 0}", fontSize = 14.sp)
                    Text("• Storage Engine: Room Database (Indexed) + Local Files", fontSize = 14.sp)
                    Text("• Auto-Pruning: Disabled (All diagnostic history is preserved permanently).", fontSize = 14.sp, color = NeonEmerald)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        coroutineScope.launch {
                            viewModel.recordingManager.deleteAllRecordings()
                            storageStats = tripRepo.getStorageStats()
                            showStorageDialog = false
                            Toast.makeText(context, "All recordings cleared", Toast.LENGTH_SHORT).show()
                        }
                    }
                ) {
                    Text("Clear All Storage", color = WarningRed, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showStorageDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    // Rename Dialog
    renamingRecording?.let { rec ->
        var newName by remember { mutableStateOf(rec.metadata.sessionName) }
        Dialog(onDismissRequest = { renamingRecording = null }) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Rename Recording", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text("Session Name") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { renamingRecording = null }) { Text("Cancel") }
                        Button(onClick = {
                            viewModel.renameRecording(rec.metadata.sessionId, newName)
                            renamingRecording = null
                        }) {
                            Text("Save")
                        }
                    }
                }
            }
        }
    }

    deleteForGood?.let { trip ->
        AlertDialog(
            onDismissRequest = { deleteForGood = null },
            title = { Text("Delete ${trip.title} for good?") },
            text = { Text("The trip and its files are removed from the phone. This can't be undone.") },
            confirmButton = {
                TextButton(onClick = { viewModel.deleteTripForGood(trip.id); deleteForGood = null }) {
                    Text("Delete for good", color = WarningRed, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = { TextButton(onClick = { deleteForGood = null }) { Text("Cancel") } }
        )
    }

    // Delete Confirmation Dialog
    deletingRecording?.let { rec ->
        val restorable = tripRows.any { it.id == rec.metadata.sessionId } && childrenByParent[rec.metadata.sessionId].isNullOrEmpty()
        AlertDialog(
            onDismissRequest = { deletingRecording = null },
            title = { Text("Delete Trip ${rec.metadata.sessionName}?") },
            text = { Text(
                if (restorable) "The trip is hidden and stays on the phone for ${com.example.data.DeletedTrips.KEEP_DAYS} days. Until then you can bring it back under \"recently deleted trips\"." else (if (audit[rec.metadata.sessionId]?.possibleMergedParent != null)
                    "Time and odometer overlap do not prove that the merged trip contains every sample. " else "") +
                    "This permanently removes this trip and its local files. Retained child legs return to the main list. Archive instead if you want to keep the original."
            ) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteRecording(rec.metadata.sessionId)
                        deletingRecording = null
                    }
                ) {
                    Text("Delete", color = WarningRed, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingRecording = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    // Carpool Add / Edit Dialog (owner request 2026-09-30)
    carpoolTargetTrip?.let { tripItem ->
        CarpoolDialog(
            existing = tripItem.carpoolEntry,
            defaultDistanceKm = tripItem.distanceKm,
            defaultWhenMs = tripItem.startMs,
            onDismiss = { carpoolTargetTrip = null },
            onSave = { d, riders, whenMs ->
                coroutineScope.launch {
                    viewModel.saveCarpool(
                        com.example.data.CarpoolCodec.CarpoolEntry(
                            idMs = tripItem.carpoolEntry?.idMs ?: whenMs,
                            tripId = tripItem.tripId,
                            dateUtc = com.example.data.RecordTime.stamp(whenMs),
                            distanceKm = d,
                            riders = riders
                        )
                    )
                    carpoolTargetTrip = null
                    Toast.makeText(context, "Carpool details saved for trip", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    // Fuel Tag Selector Dialog
    fuelTagTargetTrip?.let { (tripId, currentTag) ->
        FuelTagSelectorDialog(
            currentTag = currentTag,
            onDismiss = { fuelTagTargetTrip = null },
            onTagSelected = { station, grade, additive, dosageMl ->
                viewModel.setTripFuelTag(tripId, station, grade, additive, dosageMl)
                fuelTagTargetTrip = null
                Toast.makeText(context, "Fuel tag updated to $station ($grade)", Toast.LENGTH_SHORT).show()
            }
        )
    }

    if (confirmOverlapMerge) {
        AlertDialog(
            onDismissRequest = { confirmOverlapMerge = false },
            title = { Text("These trips overlap in time") },
            text = { Text("They look like the same drive saved twice. Readings that both trips hold are kept once. If the longer trip already covers the whole drive, you do not need to merge.") },
            confirmButton = { TextButton(onClick = {
                confirmOverlapMerge = false
                viewModel.mergeRecordings(selectedIds.toList())
            }) { Text("Merge anyway") } },
            dismissButton = { TextButton(onClick = { confirmOverlapMerge = false }) { Text("Do not merge") } }
        )
    }

    archiveCandidate?.let { (child, parent) ->
        AlertDialog(
            onDismissRequest = { archiveCandidate = null },
            title = { Text("Archive possible merged leg?") },
            text = { Text("This recording overlaps the merged run in time and odometer, but that does not prove identical data. Check both trips first. Archiving hides the separate trip from history and totals but keeps its files under the merged trip. You can restore it from retained originals. Deleting the merged trip also restores its retained legs.") },
            confirmButton = { TextButton(onClick = {
                archiveCandidate = null
                coroutineScope.launch {
                    runCatching { viewModel.archiveMergedLeg(parent, child) }
                        .onSuccess { Toast.makeText(context, "Leg archived under merged run", Toast.LENGTH_LONG).show() }
                        .onFailure { Toast.makeText(context, "Could not archive leg: ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }) { Text("Archive leg") } },
            dismissButton = { TextButton(onClick = { archiveCandidate = null }) { Text("Keep both") } }
        )
    }

    restoreCandidate?.let { (parent, child) ->
        AlertDialog(
            onDismissRequest = { restoreCandidate = null },
            title = { Text("Restore separate trip?") },
            text = { Text("This shows the original trip in the main history again. It may be counted alongside the merged trip. No files are deleted.") },
            confirmButton = { TextButton(onClick = {
                restoreCandidate = null
                coroutineScope.launch {
                    runCatching { viewModel.restoreArchivedLeg(parent, child) }
                        .onSuccess { Toast.makeText(context, "Separate trip restored", Toast.LENGTH_LONG).show() }
                        .onFailure { Toast.makeText(context, "Could not restore trip: ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }) { Text("Restore") } },
            dismissButton = { TextButton(onClick = { restoreCandidate = null }) { Text("Cancel") } }
        )
    }

    if (showFillGapDialog) {
        com.example.ui.components.FillMissingTripDialog(
            initialStartOdoKm = auditGap?.fromOdo ?: gapToFill?.prevTripEndOdoKm,
            initialEndOdoKm = auditGap?.toOdo ?: gapToFill?.startOdometerKm,
            initialStartMs = auditGap?.afterMs ?: gapToFill?.prevTripEndMs,
            initialEndMs = auditGap?.beforeMs ?: gapToFill?.startMs,
            onDismiss = {
                showFillGapDialog = false
                gapToFill = null
                auditGap = null
            },
            onSave = { request ->
                viewModel.createManualTrip(request)
                showFillGapDialog = false
                gapToFill = null
                auditGap = null
            },
            onSaveService = { request ->
                viewModel.logServiceInspection(request)
                showFillGapDialog = false
                gapToFill = null
                auditGap = null
            }
        )
    }
}

private fun formatAuditOdo(value: Double?): String =
    value?.let { String.format(Locale.US, "%,.1f", it) } ?: "unavailable"

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecordingItemCard(
    recording: SavedRecording,
    tripItem: com.example.analysis.DailyTripCostAggregator.DayTripItem? = null,
    resolvedFuelTag: FuelBrandTagger.FuelTagInfo? = null,
    auditFinding: com.example.analysis.TripHistoryAudit.Finding? = null,
    journeyLegs: List<SavedRecording> = emptyList(),
    journeyFindings: Map<String, com.example.analysis.TripHistoryAudit.Finding> = emptyMap(),
    onFillGap: (com.example.analysis.TripHistoryAudit.Gap) -> Unit = {},
    onArchiveCandidate: (String) -> Unit = {},
    children: List<com.example.data.db.entities.TripEntity> = emptyList(),
    onOpenChild: (String) -> Unit = {},
    onRestoreChild: (String) -> Unit = {},
    loadOdo: (suspend () -> List<com.example.analysis.TripFuelSummary.SamplePoint>)? = null,
    isSelected: Boolean = false,
    selectionMode: Boolean = false,
    syncState: com.example.data.BackupSyncStatus.State = com.example.data.BackupSyncStatus.State.NEVER,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onToggleSelect: (() -> Unit)? = null,
    onShareFile: (File, String) -> Unit,
    onRecalculate: (() -> Unit)? = null,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onAddOrEditCarpool: (() -> Unit)? = null,
    onEditFuelTag: (() -> Unit)? = null
) {
    val meta = recording.metadata
    var expanded by remember(meta.sessionId) { mutableStateOf(false) }
    var journeyExpanded by remember(meta.sessionId) { mutableStateOf(false) }
    var fallbackOdo by remember(meta.sessionId) { mutableStateOf<Pair<Double?, Double?>>(null to null) }
    LaunchedEffect(meta.sessionId, tripItem?.startOdometerKm, tripItem?.endOdometerKm) {
        if (tripItem?.startOdometerKm == null || tripItem.endOdometerKm == null) {
            fallbackOdo = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val points = loadOdo?.invoke().orEmpty()
                if (points.isEmpty()) null to null else {
                    val summary = com.example.analysis.TripFuelSummary.summarize(points)
                    summary.startOdometerKm to summary.endOdometerKm
                }
            }
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .testTag("recording_card_${meta.sessionId}"),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) CyberCyan.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surface
        ),
        border = if (isSelected) androidx.compose.foundation.BorderStroke(2.dp, CyberCyan) else null
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            if (journeyLegs.isNotEmpty()) {
                Text("Journey · ${journeyLegs.size + 1} legs · stops up to 120 min", color = CyberCyan, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                Text("Values and actions below are for the displayed leg only. Original recordings remain separate.", color = TextSecondaryDark, fontSize = 11.sp)
            }
            // Row 1: Checkbox, Name, Commute Tag, Fuel Brand Badge, Sync icon, Action icons
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                if (selectionMode) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = { onToggleSelect?.invoke() },
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = meta.sessionName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(6.dp))

                        // OneDrive-style sync icon (owner 2026-09-21) — use core-safe icons
                        val syncIcon = when (syncState) {
                            com.example.data.BackupSyncStatus.State.SYNCED -> Icons.Default.CheckCircle
                            com.example.data.BackupSyncStatus.State.PENDING -> Icons.Default.CloudUpload
                            com.example.data.BackupSyncStatus.State.NEVER -> Icons.Default.Warning
                        }
                        val syncTint = when (syncState) {
                            com.example.data.BackupSyncStatus.State.SYNCED -> NeonEmerald
                            com.example.data.BackupSyncStatus.State.PENDING -> ElectricAmber
                            com.example.data.BackupSyncStatus.State.NEVER -> TextSecondaryDark
                        }
                        val syncDesc = when (syncState) {
                            com.example.data.BackupSyncStatus.State.SYNCED -> "Synced to Drive"
                            com.example.data.BackupSyncStatus.State.PENDING -> "Local — needs backup"
                            com.example.data.BackupSyncStatus.State.NEVER -> "Never backed up"
                        }
                        Icon(
                            syncIcon,
                            contentDescription = syncDesc,
                            tint = syncTint,
                            modifier = Modifier.size(16.dp)
                        )
                    }

                    // Commute Slot Tag & Time + Fuel Used Tag Badge (e.g. Nayara X95, IOCL XP95, Jio-bp, Shell)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 2.dp)
                    ) {
                        if (tripItem != null) {
                            val slotColor = when (tripItem.commuteSlot) {
                                com.example.analysis.CommuteComparator.CommuteSlot.MORNING -> CyberCyan
                                com.example.analysis.CommuteComparator.CommuteSlot.EVENING -> ElectricAmber
                                com.example.analysis.CommuteComparator.CommuteSlot.OFF_PEAK -> TextSecondaryDark
                            }
                            Surface(
                                color = slotColor.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    text = "${tripItem.commuteSlotLabel} · ${tripItem.timeLabel}",
                                    color = slotColor,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                )
                            }
                        }

                        // Fuel Used Tag (e.g. Nayara X95 + mileX, IOCL XP95, Jio-bp, Shell)
                        val startMs = tripItem?.startMs ?: com.example.data.RecordTime.parseMillis(meta.startTimeUtc) ?: recording.jsonFile.lastModified()
                        val fuelTag = resolvedFuelTag ?: tripItem?.fuelTag ?: FuelBrandTagger.resolveFuelTag(startMs)
                        FuelBrandBadge(
                            fuelTag = fuelTag,
                            onClick = onEditFuelTag
                        )
                    }

                    Text(
                        text = "ID: ${meta.sessionId} • ${meta.vehicle}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }

                Row {
                    if (onRecalculate != null) {
                        IconButton(onClick = onRecalculate, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.Refresh, contentDescription = "Recalculate", tint = CyberCyan, modifier = Modifier.size(16.dp))
                        }
                    }
                    IconButton(onClick = onRename, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Edit, contentDescription = "Rename", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = "Delete", tint = WarningRed, modifier = Modifier.size(16.dp))
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Row 2: Distance, Duration, Fuel, Economy, Transactions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (tripItem != null && (tripItem.distanceKm > 0.05 || tripItem.fuelLiters > 0.01)) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "${String.format(java.util.Locale.US, "%.1f", tripItem.distanceKm)} km",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = TextPrimaryDark,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp
                            )
                            if (tripItem.durationSeconds > 0) {
                                val mins = tripItem.durationSeconds / 60
                                Text(
                                    text = " · ${mins}m",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondaryDark,
                                    fontSize = 12.sp
                                )
                            }
                            Text(
                                text = " · ${String.format(java.util.Locale.US, "%.2f", tripItem.fuelLiters)} L (₹${String.format(java.util.Locale.US, "%.0f", tripItem.fuelCost)})",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = ElectricAmber,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp
                            )
                        }
                        tripItem.kmPerLiter?.let { kmL ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "${String.format(java.util.Locale.US, "%.1f", kmL)} km/L",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = NeonEmerald,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                                (resolvedFuelTag ?: tripItem.fuelTag)?.let { ft ->
                                    Text(
                                        text = "· ⛽ ${ft.displayBadge}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = ft.brand.secondaryColor,
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${recording.transactionCount} transactions",
                            style = MaterialTheme.typography.bodySmall,
                            color = NeonEmerald,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp
                        )
                    }
                }

                Text(
                    text = com.example.data.RecordTime.dateTime(meta.startTimeUtc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            }

            // Odometer Start & End display (PID 01A6)
            run {
                val startOdo = tripItem?.startOdometerKm ?: fallbackOdo.first
                val endOdo = tripItem?.endOdometerKm ?: fallbackOdo.second
                val startOdoStr = startOdo?.let { String.format(java.util.Locale.US, "%,.1f km", it) } ?: "--"
                val endOdoStr = endOdo?.let { String.format(java.util.Locale.US, "%,.1f km", it) } ?: "--"
                val delta = if (startOdo != null && endOdo != null) endOdo - startOdo else null
                val deltaStr = delta?.let { String.format(java.util.Locale.US, " (Δ %+.1f km)", it) } ?: " (Δ --)"
                Spacer(modifier = Modifier.height(4.dp))
                Surface(
                    color = CyberCyan.copy(alpha = 0.08f),
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Default.Speed, contentDescription = null, tint = CyberCyan, modifier = Modifier.size(12.dp))
                        Text(
                            text = "ODO: Start $startOdoStr → End $endOdoStr$deltaStr",
                            color = CyberCyan,
                            fontWeight = FontWeight.Medium,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }

            auditFinding?.gap?.let { gap ->
                Text(
                    "Possible missing drive: ODO ${String.format(Locale.US, "%,.1f", gap.fromOdo)} → ${String.format(Locale.US, "%,.1f", gap.toOdo)} km (Δ +${String.format(Locale.US, "%.1f", gap.toOdo - gap.fromOdo)} km)",
                    color = WarningRed, fontSize = 11.sp
                )
                TextButton(onClick = { onFillGap(gap) }) { Text("Review / fill missing trip") }
            }
            auditFinding?.continuationOf?.let {
                Text("Previous trip ended within 120 minutes — possible same journey. Review before merging.", color = CyberCyan, fontSize = 11.sp)
            }
            auditFinding?.possibleMergedParent?.let { parent ->
                Text("Possible duplicate of merged run $parent (time and odometer overlap; verify raw data).", color = ElectricAmber, fontSize = 11.sp)
                TextButton(onClick = { onArchiveCandidate(parent) }) { Text("Review archive") }
            }

            if (journeyLegs.isNotEmpty()) {
                TextButton(onClick = { journeyExpanded = !journeyExpanded }) {
                    Text(if (journeyExpanded) "Hide journey legs" else "Show other journey legs (${journeyLegs.size})")
                }
                if (journeyExpanded) {
                    journeyLegs.forEach { leg ->
                        Column {
                            TextButton(onClick = { onOpenChild(leg.metadata.sessionId) }) {
                                Text("${leg.metadata.sessionName} · ${com.example.data.RecordTime.dateTime(leg.metadata.startTimeUtc)}")
                            }
                            journeyFindings[leg.metadata.sessionId]?.gap?.let { gap ->
                                Text("Possible missing drive: +${String.format(Locale.US, "%.1f", gap.toOdo - gap.fromOdo)} km", color = WarningRed, fontSize = 11.sp)
                                TextButton(onClick = { onFillGap(gap) }) { Text("Review / fill missing trip") }
                            }
                        }
                    }
                }
            }

            if (children.isNotEmpty()) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "Hide raw legs" else "Show raw legs (${children.size})")
                }
                if (expanded) {
                    children.forEach { child ->
                        Column {
                            TextButton(onClick = { onOpenChild(child.id) }) {
                                Text("${child.title} · ${com.example.data.RecordTime.dateTime(child.startTimeUtc)}")
                            }
                            TextButton(onClick = { onRestoreChild(child.id) }) { Text("Restore separate trip") }
                        }
                    }
                }
            }

            // Row 3: Carpool details & Net Trip cost
            if (tripItem?.carpoolEntry != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    color = NeonEmerald.copy(alpha = 0.10f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        // Top row: Rider Names & Total Carpool Earned
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Groups, contentDescription = null, tint = NeonEmerald, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                val riderText = if (tripItem.riderNames.isNotEmpty()) {
                                    "Carpool: ${tripItem.carpoolRiderCount} rider(s) (${tripItem.riderNames.joinToString(", ")})"
                                } else {
                                    "Carpool: ${tripItem.carpoolRiderCount} rider(s)"
                                }
                                Text(
                                    text = riderText,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextPrimaryDark,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = "₹${String.format(java.util.Locale.US, "%.0f", tripItem.carpoolEarned)}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = NeonEmerald,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        // Bottom row: Net Cost/Surplus Profit & Edit Button
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            val netColor = if (tripItem.isTripProfit) NeonEmerald else ElectricAmber
                            val netTxt = if (tripItem.isTripProfit) {
                                "Net: +₹${String.format(java.util.Locale.US, "%.0f", tripItem.carpoolEarned - tripItem.fuelCost)} Surplus (Profit)"
                            } else {
                                "Net Cost: ₹${String.format(java.util.Locale.US, "%.0f", tripItem.netTripCost)}"
                            }
                            Text(
                                text = netTxt,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = netColor,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f)
                            )

                            if (onAddOrEditCarpool != null) {
                                Text(
                                    text = "Edit",
                                    fontSize = 11.sp,
                                    color = CyberCyan,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clickable { onAddOrEditCarpool() }
                                        .padding(start = 8.dp, top = 2.dp, bottom = 2.dp)
                                )
                            }
                        }
                    }
                }
            } else if (onAddOrEditCarpool != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = onAddOrEditCarpool,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(26.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, tint = NeonEmerald, modifier = Modifier.size(12.dp))
                        Spacer(Modifier.width(3.dp))
                        Text("Add Carpool", fontSize = 11.sp, color = NeonEmerald)
                    }
                }
            }

            // Row 4: Tank level % (PID 012F)
            if (meta.startFuelPercent != null && meta.endFuelPercent != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val delta = meta.fuelDeltaPercent ?: (meta.endFuelPercent - meta.startFuelPercent)
                    val isRefuel = delta >= 3.0
                    val deltaCol = if (isRefuel) NeonEmerald else if (delta < 0) ElectricAmber else TextSecondaryDark
                    val deltaSign = if (delta > 0) "+" else ""
                    Surface(
                        color = deltaCol.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(Icons.Default.LocalGasStation, contentDescription = null, tint = deltaCol, modifier = Modifier.size(12.dp))
                            Text(
                                text = "⛽ ${String.format(java.util.Locale.US, "%.1f", meta.startFuelPercent)}% → ${String.format(java.util.Locale.US, "%.1f", meta.endFuelPercent)}% ($deltaSign${String.format(java.util.Locale.US, "%.1f", delta)}%)" +
                                    if (isRefuel) " • Refuel Brim" else "",
                                color = deltaCol,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Divider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            Spacer(modifier = Modifier.height(6.dp))

            // Export Actions Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (recording.zipFile != null && recording.zipFile.exists()) {
                    OutlinedButton(
                        onClick = { onShareFile(recording.zipFile, "application/zip") },
                        modifier = Modifier.weight(1f).height(34.dp),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) {
                        Text("ZIP BUNDLE", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = CyberCyan)
                    }
                }

                OutlinedButton(
                    onClick = { onShareFile(recording.transactionCsvFile, "text/csv") },
                    modifier = Modifier.weight(1f).height(34.dp),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) {
                    Text("TX CSV", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }

                OutlinedButton(
                    onClick = { onShareFile(recording.samplesCsvFile, "text/csv") },
                    modifier = Modifier.weight(1f).height(34.dp),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) {
                    Text("SAMPLES", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }

                OutlinedButton(
                    onClick = { onShareFile(recording.jsonFile, "application/json") },
                    modifier = Modifier.weight(1f).height(34.dp),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) {
                    Text("JSON", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

private fun shareFile(context: Context, file: File, mimeType: String) {
    if (!file.exists() || file.length() == 0L) {
        Toast.makeText(context, "File does not exist or is empty", Toast.LENGTH_SHORT).show()
        return
    }

    try {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Share ${file.name}")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    } catch (e: Exception) {
        Toast.makeText(context, "Share error: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
    }
}

/** One labelled sparkline with first → last and drift % (needs >= 2 points to draw). */
@Composable
private fun TrendRow(label: String, values: List<Double>, fmt: String, color: Color) {
    if (values.size < 2) return
    val first = values.first()
    val last = values.last()
    val driftLabel = com.example.data.Fmt.driftLabel(first, last)
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, color = TextSecondaryDark, fontSize = 12.sp)
            Text(
                "${String.format(fmt, first)} → ${String.format(fmt, last)} ($driftLabel)",
                color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold
            )
        }
        SimpleLineChart(
            values.map { it.toFloat() },
            Modifier.fillMaxWidth().height(48.dp),
            color
        )
    }
}

/** True when a trip starts before an earlier one has ended (start to end, epoch ms). */
internal fun tripsOverlapInTime(times: List<Pair<Long, Long>>): Boolean {
    var end = Long.MIN_VALUE
    return times.sortedBy { it.first }.any { (s, e) -> (s < end).also { end = maxOf(end, e) } }
}

internal fun mergedLegCheckText(r: com.example.data.MergedLegVerifier.Result?): String = when {
    r == null -> "Comparing every reading…"
    r.error != null -> "Not checked: ${r.error}. Keep this trip."
    r.readings == 0 -> "This trip has no readings to compare. Keep it."
    !r.allReadingsInMerged -> "KEEP THIS TRIP: ${r.missing} of ${r.readings} readings are missing in the merged trip" +
        (r.firstMissing?.let { " (first at $it)" } ?: "") + (if (r.unreadable > 0) ", ${r.unreadable} damaged rows" else "") + "."
    else -> "All ${r.readings} readings are in the merged trip" +
        (if (r.closeInTime > 0) " (${r.closeInTime} with a time up to ${com.example.data.MergedLegVerifier.TOLERANCE_MS} ms different)" else "") + "." +
        if (r.onlyInLeg.isEmpty()) " Nothing else would be lost." else " Deleting still loses: ${r.onlyInLeg.joinToString()}. Archive keeps them."
}
