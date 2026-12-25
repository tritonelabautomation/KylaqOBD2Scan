package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.FuelLogCodec
import com.example.data.BunkNozzleStore
import com.example.data.RefuelBunkRecord
import com.example.ui.components.BunkNozzleCard
import com.example.ui.components.RefuelLoggingDialog
import com.example.ui.components.XyPlot
import com.example.ui.components.XySeries
import com.example.ui.theme.CyberCyan
import com.example.ui.theme.ElectricAmber
import com.example.ui.theme.NeonEmerald
import com.example.ui.theme.TextSecondaryDark
import com.example.ui.theme.WarningRed
import com.example.ui.viewmodel.MainViewModel
import java.text.SimpleDateFormat
import kotlinx.coroutines.launch
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Fuelio/VehIQ-style fill-up journal: manual fuel logs with price, station and grade, plus the
 * cost & efficiency statistics they unlock (km/L from odometer deltas, ₹/km, 30-day spend) and a
 * per-tank efficiency chart. Logging a grade (X95 / regular) also stamps the live OBD tank
 * segment so the X95 comparison gets ground truth instead of heuristics.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FuelCostsScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val repo = viewModel.fuelLogRepository
    var refresh by remember { mutableStateOf(0) }
    val fuelChangeTick by repo.changeTick.collectAsState()
    val entries = remember(refresh, fuelChangeTick) { repo.entries() }
    val stats = remember(refresh, fuelChangeTick) { repo.stats() }
    var showAdd by remember { mutableStateOf(false) }
    val lastBackupMs by viewModel.settingsRepository.lastBackupTimestamp.collectAsState()
    val overfillAuditItems by viewModel.overfillAuditItems.collectAsState()

    // Since-refuel tracking (owner 2026-09-19): detected level-rise events and the app's own
    // consumption since the newest one - the cluster's SINCE REFUEL tab, plus what the cluster
    // cannot show: the pump-litre calibration of the app's estimate.
    val refuelEvents by viewModel.refuelEventsFlow().collectAsState(initial = emptyList())
    var sinceRefuel by remember { mutableStateOf<com.example.analysis.SinceRefuelStats.Stats?>(null) }
    LaunchedEffect(refresh, fuelChangeTick, refuelEvents) {
        sinceRefuel = viewModel.sinceRefuelStats()
        viewModel.refreshOverfillAuditAndTankCapacity()
        viewModel.refreshFullTanks()
    }
    val fullTanks by viewModel.fullTanks.collectAsState()

    // Driving Data, the cluster's three tabs (owner 2026-09-19, infotainment photo): SINCE START
    // is the live session, SINCE REFUEL the detected-event window, LONG-TERM everything recorded.
    var ddTab by remember { mutableStateOf(1) }
    var sinceStart by remember { mutableStateOf<com.example.analysis.SinceRefuelStats.Stats?>(null) }
    var longTerm by remember { mutableStateOf<com.example.analysis.SinceRefuelStats.Stats?>(null) }
    var odoNow by remember { mutableStateOf<Double?>(null) }
    var levelNow by remember { mutableStateOf<Double?>(null) }
    var capacityL by remember { mutableStateOf(50.0) }
    LaunchedEffect(refresh, fuelChangeTick, refuelEvents, ddTab) {
        if (ddTab == 0) sinceStart = viewModel.sinceStartStats()
        if (ddTab == 2) longTerm = viewModel.longTermStats()
        odoNow = viewModel.currentOdoKm()
        levelNow = viewModel.currentLevelPct()
        capacityL = BunkNozzleStore.resolveTankCapacityL(context, viewModel.tankCapacityL())
    }
    // SINCE START is live: while that tab is open the tiles re-read the in-RAM session rows.
    LaunchedEffect(ddTab) {
        while (ddTab == 0) {
            sinceStart = viewModel.sinceStartStats()
            odoNow = viewModel.currentOdoKm()
            levelNow = viewModel.currentLevelPct()
            kotlinx.coroutines.delay(5_000)
        }
    }
    var editTarget by remember { mutableStateOf<FuelLogCodec.FuelEntry?>(null) }

    // Restart-refuel popup answer: open the entry dialog with the detected estimate prefilled.
    var receiptPrefill by remember { mutableStateOf<MainViewModel.ReceiptPrefill?>(null) }
    val prefillFlow by viewModel.receiptPrefill.collectAsState()
    LaunchedEffect(prefillFlow) {
        prefillFlow?.let {
            receiptPrefill = it
            showAdd = true
            viewModel.consumeReceiptPrefill()
        }
    }
    val cur by viewModel.settingsRepository.currencySymbol.collectAsState()

    LaunchedEffect(Unit) { if (viewModel.takeQuickAdd("fuel")) showAdd = true }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Fuel expense tracker", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = CyberCyan)
                    }
                },
                actions = {
                    IconButton(onClick = { showAdd = true }) {
                        Icon(Icons.Default.Add, contentDescription = "Log refuel", tint = NeonEmerald)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 12.dp)
        ) {
            item {
                RefuelTrackerCard(
                    events = refuelEvents,
                    since = sinceRefuel,
                    sinceStart = sinceStart,
                    longTerm = longTerm,
                    odoKm = odoNow,
                    levelPct = levelNow,
                    capacityL = capacityL,
                    tab = ddTab,
                    onTab = { ddTab = it }
                )
            }

            fullTanks?.takeIf { it.tanks.isNotEmpty() }?.let { result ->
                item(key = "full-tank-check") { FullTankCard(result) }
            }

            val pendingOverfills = overfillAuditItems.filter { it.needsUserConfirmation }
            if (pendingOverfills.isNotEmpty()) {
                item(key = "overfill-review-banner") {
                    SuspectedOverfillReviewCard(
                        items = pendingOverfills,
                        onAnswer = { idMs, overfilled ->
                            viewModel.setFillOverfillStatus(idMs, overfilled)
                            refresh++
                        }
                    )
                }
            }

            // Petrol Bunk & Dispenser Nozzle Auto-Cut Profiler
            item {
                BunkNozzleCard(
                    onOpenLogger = { editTarget = null; showAdd = true },
                    externalRefreshKey = refresh + fuelChangeTick.toInt(),
                    onUpdateOverfillStatus = { idMs, flag ->
                        viewModel.setFillOverfillStatus(idMs, flag)
                        refresh++
                    }
                )
            }

            // ── REPLICATED from owner reference screen 3 (OBDeleven Fuel expense tracker) ──
            item {
                Column(Modifier.fillMaxWidth().background(Color(0xFF1C1C1E), RoundedCornerShape(14.dp)).padding(14.dp)) {
                    Text("Overview", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.LocalGasStation, null, tint = Color(0xFF8E8E93), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text("%.1f l".format(entries.sumOf { it.liters }), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                Text("Total fuel amount", color = Color(0xFF8E8E93), fontSize = 10.sp)
                            }
                        }
                        Box(Modifier.width(1.dp).height(34.dp).background(Color(0xFF2C2C2E)))
                        Row(Modifier.weight(1f).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.AccountBalanceWallet, null, tint = Color(0xFF8E8E93), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("%.2f".format(entries.sumOf { it.liters * it.pricePerL }), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.width(4.dp))
                                    Icon(Icons.Default.Payments, null, tint = Color(0xFF8E8E93), modifier = Modifier.size(12.dp))
                                }
                                Text("Total spent", color = Color(0xFF8E8E93), fontSize = 10.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = { editTarget = null; showAdd = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0A84FF))
                    ) {
                        Text("Add fuel expense", color = Color.White, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.Default.Add, null, tint = Color.White, modifier = Modifier.size(16.dp))
                    }
                }
            }
            item { Text("MORE ANALYTICS (Kylaq extras)", color = TextSecondaryDark, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp)) }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FuelStatChip("AVG", stats.avgKmPerL?.let { String.format(java.util.Locale.US, "%.1f km/L", it) } ?: "--", NeonEmerald, Modifier.weight(1f))
                    FuelStatChip("LAST", stats.lastKmPerL?.let { String.format(java.util.Locale.US, "%.1f km/L", it) } ?: "--", NeonEmerald, Modifier.weight(1f))
                    FuelStatChip("$cur/L", stats.lastPricePerL?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "--", TextSecondaryDark, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FuelStatChip("$cur/KM", stats.costPerKm?.let { String.format(java.util.Locale.US, "%.2f", it) } ?: "--", CyberCyan, Modifier.weight(1f))
                    FuelStatChip("30-DAY $cur", stats.cost30d?.let { String.format(java.util.Locale.US, "%.0f", it) } ?: "--", ElectricAmber, Modifier.weight(1f))
                    FuelStatChip("MONTH $cur", stats.costThisMonth?.let { String.format(java.util.Locale.US, "%.0f", it) } ?: "--", ElectricAmber, Modifier.weight(1f))
                }
                val stationStats = repo.stationStats()
                if (stationStats.isNotEmpty()) {
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "STATION INTELLIGENCE (from your own log)",
                                color = TextSecondaryDark, fontSize = 11.sp, fontWeight = FontWeight.Bold
                            )
                            stationStats.take(4).forEach { st ->
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(st.name, color = Color.White, fontSize = 11.sp, modifier = Modifier.weight(1f))
                                    Text("${st.visits}x", color = TextSecondaryDark, fontSize = 10.sp)
                                    Text(String.format(java.util.Locale.US, "avg %.1f", st.avgPrice), color = CyberCyan, fontSize = 10.sp)
                                    Text(String.format(java.util.Locale.US, "best %.1f", st.bestPrice), color = NeonEmerald, fontSize = 10.sp)
                                }
                            }
                        }
                    }
                }
            }
            item {
                val chronological = entries.sortedBy { it.idMs }
                val points = mutableListOf<Pair<Float, Float>>()
                for (i in 1 until chronological.size) {
                    val prevOdo = chronological[i - 1].odometerKm
                    val odo = chronological[i].odometerKm
                    if (prevOdo != null && odo != null && odo > prevOdo && chronological[i].liters > 0.5f) {
                        points.add(odo.toFloat() to ((odo - prevOdo) / chronological[i].liters).toFloat())
                    }
                }
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            "Efficiency per tank (odometer-based, like Fuelio)",
                            color = TextSecondaryDark, fontSize = 12.sp
                        )
                        if (points.size >= 2) {
                            XyPlot(
                                series = listOf(XySeries("km/L", NeonEmerald, points)),
                                xLabel = "odometer km",
                                yLabel = "km/L",
                                height = 170.dp
                            )
                        } else {
                            Text(
                                "Log at least two fill-ups WITH odometer to draw the curve.",
                                color = TextSecondaryDark, fontSize = 12.sp,
                                modifier = Modifier.padding(vertical = 18.dp)
                            )
                        }
                    }
                }
            }
            item {
                Text(
                    "FILL-UP LOG (${entries.size})",
                    color = TextSecondaryDark, fontSize = 11.sp, fontWeight = FontWeight.Bold
                )
            }
            if (entries.isEmpty()) {
                item {
                    Text(
                        "No fill-ups logged yet. Tap + to record your next refuel — grade, litres, " +
                            "price and odometer. OBD log fuel stays independent; this journal adds " +
                            "money and ground-truth grade.",
                        color = TextSecondaryDark, fontSize = 12.sp
                    )
                }
            }
            val chronologicalForPrev = entries.sortedBy { it.idMs }
            val prevOdoById = mutableMapOf<Long, Double?>()
            chronologicalForPrev.forEachIndexed { idx, e -> prevOdoById[e.idMs] = if (idx > 0) chronologicalForPrev[idx - 1].odometerKm else null }
            val intervalById = stats.intervals.toMap()
            val auditByEntryId = overfillAuditItems.mapNotNull { item ->
                item.fuelEntryIdMs?.let { it to item }
            }.toMap()
            val descending = entries.sortedByDescending { it.idMs }
            var currentMonth = ""
            descending.forEach { entry ->
                val monthCal = java.util.Calendar.getInstance().apply { timeInMillis = entry.idMs }
                val monthKey = String.format(java.util.Locale.US, "%04d-%02d", monthCal.get(java.util.Calendar.YEAR), monthCal.get(java.util.Calendar.MONTH) + 1)
                if (monthKey != currentMonth) {
                    currentMonth = monthKey
                    item(key = "month-$monthKey") {
                        Text(
                            monthLabel(entry.idMs),
                            color = TextSecondaryDark, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
                item(key = entry.idMs) {
                    val syncState = com.example.data.BackupSyncStatus.forItem(lastBackupMs, entry.idMs)
                    val auditItem = auditByEntryId[entry.idMs]
                    val effectiveOverfilled = entry.overfilledAfterAutoCut ?: auditItem?.overfilledAfterAutoCut
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.LocalGasStation,
                                contentDescription = null,
                                tint = when (entry.grade) {
                                    FuelLogCodec.GRADE_X95 -> NeonEmerald
                                    FuelLogCodec.GRADE_REGULAR -> ElectricAmber
                                    else -> TextSecondaryDark
                                },
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(entry.dateUtc.take(10), color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(1f))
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
                                    Icon(syncIcon, contentDescription = null, tint = syncTint, modifier = Modifier.size(12.dp))
                                    Spacer(Modifier.width(6.dp))
                                    entry.odometerKm?.let {
                                        Text(
                                            java.text.DecimalFormat("#,###").format(it) + " km",
                                            color = TextSecondaryDark, fontSize = 10.sp,
                                            modifier = Modifier.padding(end = 8.dp)
                                        )
                                    }
                                    val prev = prevOdoById[entry.idMs]
                                    if (entry.odometerKm != null && prev != null && entry.odometerKm > prev) {
                                        Text(String.format(java.util.Locale.US, "+%.0f km", entry.odometerKm - prev), color = TextSecondaryDark, fontSize = 10.sp)
                                    }
                                }
                                Text(
                                    String.format(java.util.Locale.US, "%.2f L  ·  ₹%.2f/L  ·  ₹%.0f", entry.liters, entry.pricePerL, entry.totalCost),
                                    color = TextSecondaryDark, fontSize = 10.sp
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val kmL = intervalById[entry.idMs]
                                    Text(
                                        if (kmL != null) String.format(java.util.Locale.US, "km/L: %.2f", kmL) else "km/L: --",
                                        color = if (kmL != null) NeonEmerald else TextSecondaryDark,
                                        fontSize = 11.sp, fontWeight = FontWeight.Bold
                                    )
                                    if (kmL != null && kmL > 0.1) {
                                        Text(String.format(java.util.Locale.US, "₹%.2f/km", entry.pricePerL / kmL), color = CyberCyan, fontSize = 10.sp)
                                    }
                                    if (entry.partial) {
                                        Text("PARTIAL", color = ElectricAmber, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                if (entry.station.isNotBlank() || entry.note.isNotBlank() || entry.hasAdditive) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        if (entry.hasAdditive) {
                                            Text(
                                                text = "🧪 ${entry.additive ?: "Additive"}${entry.additiveDosageMl?.let { " (${String.format(java.util.Locale.US, "%.0fml", it)})" } ?: ""}",
                                                color = NeonEmerald,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        if (entry.station.isNotBlank()) {
                                            Icon(Icons.Default.Place, contentDescription = null, tint = TextSecondaryDark, modifier = Modifier.size(12.dp))
                                            Text(entry.station, color = TextSecondaryDark, fontSize = 10.sp)
                                        }
                                        if (entry.note.isNotBlank()) {
                                            Icon(Icons.Default.Note, contentDescription = "Note", tint = TextSecondaryDark, modifier = Modifier.size(12.dp))
                                        }
                                    }
                                }
                                if (!entry.partial) {
                                    Spacer(Modifier.height(2.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        when (effectiveOverfilled) {
                                            false -> {
                                                Surface(
                                                    shape = RoundedCornerShape(4.dp),
                                                    color = NeonEmerald.copy(alpha = 0.15f),
                                                    modifier = Modifier.clickable {
                                                        viewModel.setFillOverfillStatus(entry.idMs, true)
                                                        refresh++
                                                    }
                                                ) {
                                                    Text(
                                                        "✓ AUTO-CUTOFF · tap if overfilled",
                                                        color = NeonEmerald,
                                                        fontSize = 9.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                            true -> {
                                                Surface(
                                                    shape = RoundedCornerShape(4.dp),
                                                    color = ElectricAmber.copy(alpha = 0.18f),
                                                    modifier = Modifier.clickable {
                                                        viewModel.setFillOverfillStatus(entry.idMs, false)
                                                        refresh++
                                                    }
                                                ) {
                                                    Text(
                                                        "⚠ OVERFILLED PAST AUTO-CUT · tap if auto-cut",
                                                        color = ElectricAmber,
                                                        fontSize = 9.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                            null -> {
                                                val suspected = auditItem?.isSuspectedOverfill == true
                                                Text(
                                                    if (suspected) "⚠ > Auto-cut? Filled past cutoff:" else "Filled past auto-cut?",
                                                    color = if (suspected) ElectricAmber else TextSecondaryDark,
                                                    fontSize = 9.sp,
                                                    fontWeight = if (suspected) FontWeight.Bold else FontWeight.Normal
                                                )
                                                Surface(
                                                    shape = RoundedCornerShape(4.dp),
                                                    color = ElectricAmber.copy(alpha = 0.18f),
                                                    modifier = Modifier.clickable {
                                                        viewModel.setFillOverfillStatus(entry.idMs, true)
                                                        refresh++
                                                    }
                                                ) {
                                                    Text(
                                                        "Yes",
                                                        color = ElectricAmber,
                                                        fontSize = 9.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                                Surface(
                                                    shape = RoundedCornerShape(4.dp),
                                                    color = NeonEmerald.copy(alpha = 0.16f),
                                                    modifier = Modifier.clickable {
                                                        viewModel.setFillOverfillStatus(entry.idMs, false)
                                                        refresh++
                                                    }
                                                ) {
                                                    Text(
                                                        "No",
                                                        color = NeonEmerald,
                                                        fontSize = 9.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            IconButton(onClick = { editTarget = entry; showAdd = true }) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit entry", tint = TextSecondaryDark, modifier = Modifier.size(18.dp))
                            }
                            IconButton(onClick = {
                                repo.delete(entry.idMs)
                                BunkNozzleStore.delete(context, entry.idMs)
                                viewModel.refreshOverfillAuditAndTankCapacity()
                                refresh++
                                viewModel.triggerImmediateBackup()
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete", tint = WarningRed, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAdd) {
        val fallbackPreLevel = refuelEvents.firstOrNull()?.levelBeforePct
            ?: viewModel.settingsRepository.lastLevelStamp()?.second
            ?: levelNow
        val pairedBunk = remember(editTarget) {
            editTarget?.let { target ->
                com.example.analysis.AutoCutOverfillAuditor.findMatchingBunkRecord(
                    target,
                    BunkNozzleStore.getAll(context)
                )
            }
        }
        RefuelLoggingDialog(
            initialLiters = editTarget?.liters ?: receiptPrefill?.liters,
            initialPrice = editTarget?.pricePerL,
            initialOdoKm = editTarget?.odometerKm ?: receiptPrefill?.odoKm ?: odoNow,
            initialPreLevelPct = if (editTarget != null) pairedBunk?.startLevelPercent else (receiptPrefill?.levelBeforePct ?: fallbackPreLevel),
            initialPostLevelPct = if (editTarget != null) pairedBunk?.autoCutPercent else (receiptPrefill?.levelAfterPct ?: levelNow),
            initialStation = editTarget?.station ?: "",
            initialGrade = editTarget?.grade ?: FuelLogCodec.GRADE_X95,
            initialNote = editTarget?.note ?: "",
            existingIdMs = editTarget?.idMs,
            existingTimestampUtc = editTarget?.dateUtc,
            existingBunkRecord = pairedBunk,
            initialOverfilledAfterAutoCut = editTarget?.overfilledAfterAutoCut ?: pairedBunk?.overfilledAfterAutoCut,
            onDismiss = { showAdd = false; editTarget = null; receiptPrefill = null },
            onSaved = { record ->
                editTarget?.let { repo.delete(it.idMs) }
                repo.add(
                    FuelLogCodec.FuelEntry(
                        idMs = record.idMs,
                        dateUtc = record.timestampUtc,
                        liters = record.pumpLitres,
                        pricePerL = record.pricePerL,
                        odometerKm = record.odometerKm,
                        station = record.stationName,
                        grade = record.fuelGrade,
                        note = record.note,
                        partial = editTarget?.partial ?: false,
                        additive = record.additiveName,
                        additiveDosageMl = record.additiveDosageMl,
                        additiveCost = record.additiveCost,
                        overfilledAfterAutoCut = record.overfilledAfterAutoCut
                    )
                )
                viewModel.calibrateAfterFuelEntry(record.pumpLitres, record.odometerKm, editTarget?.partial ?: false)
                viewModel.triggerImmediateBackup()
                if (record.fuelGrade != FuelLogCodec.GRADE_UNKNOWN) {
                    viewModel.tagFuelGrade(record.fuelGrade)
                }
                record.odometerKm?.let { viewModel.maintenanceRepository.setCurrentOdometerKm(it) }
                refresh++
                showAdd = false
                editTarget = null
                receiptPrefill = null
            }
        )
    }
}

private fun monthLabel(idMs: Long): String {
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = idMs }
    return String.format(java.util.Locale.US, "%s %d",
        cal.getDisplayName(java.util.Calendar.MONTH, java.util.Calendar.LONG, java.util.Locale.US),
        cal.get(java.util.Calendar.YEAR))
}

@Composable
private fun FuelStatChip(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp))
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(label, color = TextSecondaryDark, fontSize = 9.sp)
        Text(value, color = color, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

/**
 * Driving Data card (owner 2026-09-19, infotainment photo): the cluster's three tabs -
 * SINCE START / SINCE REFUEL / LONG-TERM - with its four tiles (consumption, time, trip,
 * avg speed), plus two the cluster cannot show: the current odometer from PID 01A6 and an
 * EST range (level x capacity x the selected tab's km/L). All tabs share one integrator, so
 * they never disagree about a litre; the detected-refuel list stays under the tiles.
 */
@Composable
private fun RefuelTrackerCard(
    events: List<com.example.data.db.entities.RefuelEventEntity>,
    since: com.example.analysis.SinceRefuelStats.Stats?,
    sinceStart: com.example.analysis.SinceRefuelStats.Stats?,
    longTerm: com.example.analysis.SinceRefuelStats.Stats?,
    odoKm: Double?,
    levelPct: Double?,
    capacityL: Double,
    tab: Int,
    onTab: (Int) -> Unit
) {
    Column(
        Modifier.fillMaxWidth().background(Color(0xFF1C1C1E), RoundedCornerShape(14.dp)).padding(14.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.LocalGasStation, null, tint = Color(0xFF8E8E93), modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Driving data", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth().background(Color(0xFF2C2C2E), RoundedCornerShape(8.dp))) {
            listOf("SINCE START", "SINCE REFUEL", "LONG-TERM").forEachIndexed { i, label ->
                val selected = tab == i
                Text(
                    label,
                    color = if (selected) Color.White else Color(0xFF8E8E93),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onTab(i) }
                        .background(
                            if (selected) Color(0xFFE8384F) else Color.Transparent,
                            RoundedCornerShape(8.dp)
                        )
                        .padding(vertical = 6.dp)
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        val shown = when (tab) { 0 -> sinceStart; 1 -> since; else -> longTerm }
        if (tab == 1 && (events.firstOrNull() == null || since == null)) {
            Text(
                "No refuel detected yet. The app watches the tank level PID (012F) for a rise of " +
                    "4 % or more across a stop or a session gap - your auto-cut fills, engine off " +
                    "at the pump, are exactly that event. Drive once after a fill and this tab " +
                    "starts tracking distance, litres and km/L since it.",
                color = Color(0xFF8E8E93), fontSize = 12.sp
            )
        } else {
            Row(Modifier.fillMaxWidth()) {
                StatBlock(shown?.kmL?.let { "%.1f km/l".format(it) } ?: "--", "Consumption", Modifier.weight(1f))
                StatBlock(drivingDataTime(shown), "Time", Modifier.weight(1f))
                StatBlock(shown?.let { "%.0f km".format(it.distanceKm) } ?: "--", "Trip", Modifier.weight(1f))
                StatBlock(shown?.avgSpeedKmh?.let { "%.0f km/h".format(it) } ?: "--", "Avg speed", Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth()) {
                StatBlock(odoKm?.let { "%.1f km".format(it) } ?: "--", "Odo now", Modifier.weight(1f))
                StatBlock(
                    com.example.analysis.SinceRefuelStats.rangeKm(levelPct, capacityL, shown?.kmL)
                        ?.let { "%.0f km".format(it) } ?: "--",
                    "Range (est)",
                    Modifier.weight(1f)
                )
            }
        }
        if (events.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            events.take(4).forEach { ev ->
                val when_ = com.example.data.RecordTime.display(ev.tsEndMs)
                val pump = ev.calibratedPumpL
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(when_, color = Color(0xFF8E8E93), fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Text(
                        pump?.let { "+%.2f L pump".format(it) } ?: "+%.1f L est".format(ev.estLitres),
                        color = if (pump != null) Color(0xFF34C759) else Color(0xFFFFAB91),
                        fontSize = 12.sp, fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        ev.odoKm?.let { "%.0f km".format(it) } ?: "-- km",
                        color = Color(0xFF8E8E93), fontSize = 12.sp
                    )
                }
                if (pump != null && ev.estLitres > 0.05) {
                    Text(
                        "app estimate was %.2f L - ratio %.3f (level rise %.1f pts)"
                            .format(ev.estLitres, ev.estLitres / pump, ev.levelAfterPct - ev.levelBeforePct),
                        color = Color(0xFF8E8E93), fontSize = 11.sp
                    )
                }
            }
        }
    }
}

/** Litres pumped against litres calculated, per full tank. */
@Composable
private fun FullTankCard(result: com.example.analysis.FullTankCheck.Result) {
    val grey = Color(0xFF8E8E93)
    Column(Modifier.fillMaxWidth().background(Color(0xFF1C1C1E), RoundedCornerShape(14.dp)).padding(14.dp)) {
        Text("Full tank check", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            result.factor?.let {
                "The pump gives %.1f %% %s fuel than the app calculates (%d full tank%s).".format(
                    kotlin.math.abs(it - 1.0) * 100.0, if (it >= 1.0) "more" else "less", result.usedTanks, if (result.usedTanks == 1) "" else "s"
                )
            } ?: "No full tank could be compared yet. Fill up to the first click, enter the litres and the odometer, and record all drives in between.",
            color = Color.White, fontSize = 12.sp
        )
        result.tanks.takeLast(4).reversed().forEach { t ->
            Spacer(Modifier.height(8.dp))
            Text(
                "%s: %.0f km, pumped %.1f L, calculated %.1f L".format(com.example.data.RecordTime.display(t.filledMs).take(11), t.toKm - t.fromKm, t.pumpL, t.appL),
                color = grey, fontSize = 12.sp
            )
            Text(
                when (t.verdict) {
                    com.example.analysis.FullTankCheck.Verdict.USED ->
                        "Real mileage %.1f km/L".format((t.toKm - t.fromKm) / t.pumpL)
                    com.example.analysis.FullTankCheck.Verdict.OVERFILLED -> "Not used: filled past the first click"
                    com.example.analysis.FullTankCheck.Verdict.NOT_ENOUGH_RECORDED ->
                        "Not used: only %.0f of %.0f km recorded".format(t.recordedKm, t.toKm - t.fromKm)
                    com.example.analysis.FullTankCheck.Verdict.IMPLAUSIBLE -> "Not used: check litres and odometer of this receipt"
                },
                color = if (t.verdict == com.example.analysis.FullTankCheck.Verdict.USED) Color(0xFF34C759) else Color(0xFFFFAB91), fontSize = 12.sp
            )
        }
        Spacer(Modifier.height(6.dp))
        Text("Recorded values are never changed. Trips show the corrected mileage as an extra line.", color = grey, fontSize = 11.sp)
    }
}

/** Cluster wording: whole days above a day ("1 Days"), otherwise "17:54 h". */
private fun drivingDataTime(s: com.example.analysis.SinceRefuelStats.Stats?): String {
    val sec = s?.durationSec ?: return "--"
    return if (sec >= 86_400) "%d Days".format(sec / 86_400)
    else "%d:%02d h".format(sec / 3600, (sec % 3600) / 60)
}

@Composable
private fun StatBlock(value: String, label: String, modifier: Modifier = Modifier) {
    // weight() is a RowScope/ColumnScope extension - it can only be applied by the PARENT row,
    // which is why it arrives as a parameter instead of being claimed in here.
    Column(modifier) {
        Text(value, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(label, color = Color(0xFF8E8E93), fontSize = 11.sp)
    }
}

@Composable
private fun SuspectedOverfillReviewCard(
    items: List<com.example.analysis.AutoCutOverfillAuditor.FillAuditItem>,
    onAnswer: (Long, Boolean) -> Unit
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1C1C1E)),
        border = androidx.compose.foundation.BorderStroke(1.dp, ElectricAmber.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = ElectricAmber, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        "DID THE STATION FILL PAST AUTO-CUTOFF? (${items.size})",
                        color = ElectricAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "Confirm Yes or No so filler-neck top-offs don't skew your auto-cutoff profile or calibrated tank size.",
                        color = TextSecondaryDark,
                        fontSize = 10.sp
                    )
                }
            }

            items.take(6).forEach { item ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF2C2C2E),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        val dateStr = item.dateUtc.take(10).ifBlank { "Past fill-up" }
                        val odoStr = item.odometerKm?.let { String.format(Locale.US, " · %.0f km", it) } ?: ""
                        Text(
                            "$dateStr · ${item.stationName} · ${String.format(Locale.US, "%.2f L", item.pumpLitres)}$odoStr",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (item.reason.isNotBlank()) {
                            Text(item.reason, color = ElectricAmber, fontSize = 10.sp, lineHeight = 14.sp)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { onAnswer(item.idMs, false) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("No · Stopped at Auto-Cut", color = NeonEmerald, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                            Button(
                                onClick = { onAnswer(item.idMs, true) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = ElectricAmber),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("Yes · Overfilled", color = Color.Black, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}
