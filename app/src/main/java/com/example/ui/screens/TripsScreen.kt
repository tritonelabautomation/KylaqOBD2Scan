package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.db.entities.TripEntity
import com.example.ui.theme.*
import com.example.ui.viewmodel.MainViewModel
import java.util.Locale

/**
 * Trips ledger screen.
 *
 * When individual "legs" are merged into a consolidated run, each leg carries a non-null
 * [TripEntity.mergedIntoId]. The repository already hides those child legs via
 * [com.example.data.db.TripRepository.masterTripsFlow] (WHERE mergedIntoId IS NULL), so the list
 * shows a single consolidated master "Merged Run" instead of every individual leg.
 *
 * Every trip card shows the odometer delta line:
 *   ODO: Start X,XXX.X km → End X,XXX.X km (Δ +XX.X km)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TripsScreen(
    viewModel: MainViewModel,
    onNavigateToTripDetail: (String) -> Unit,
    onBack: () -> Unit
) {
    val tripRepo = viewModel.recordingManager.tripRepository

    // Masters only (child legs are hidden because mergedIntoId IS NOT NULL for them).
    val masterTrips by tripRepo.masterTripsFlow.collectAsState(initial = emptyList())
    // Full set used solely to detect whether a master has merged child legs.
    val allTrips by tripRepo.allTripsFlow.collectAsState(initial = emptyList())

    val childCountByMaster: Map<String, Int> = remember(allTrips) {
        allTrips
            .filter { it.mergedIntoId != null }
            .groupingBy { it.mergedIntoId!! }
            .eachCount()
    }

    var showFillDialog by remember { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Trips Ledger", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.White)
                        Text(
                            text = "${masterTrips.size} run${if (masterTrips.size == 1) "" else "s"} • merged legs hidden",
                            color = TextSecondaryDark,
                            fontSize = 11.sp
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = Color.White)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkCanvas)
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { showFillDialog = true },
                containerColor = CyberCyan,
                contentColor = Color.Black,
                modifier = Modifier.testTag("fab_fill_missing_trip")
            ) {
                Icon(Icons.Default.Add, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Fill Missing Trip")
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(DarkCanvas)
                .padding(padding)
        ) {
            if (masterTrips.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.ReceiptLong, contentDescription = null, tint = TextSecondaryDark, modifier = Modifier.size(48.dp))
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "No trips recorded yet.\nUse the + button to log a drive or a service / bay run.",
                            color = TextSecondaryDark,
                            fontSize = 13.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(masterTrips, key = { it.id }) { trip ->
                        val isMergedRun = (childCountByMaster[trip.id] ?: 0) > 0
                        TripLedgerCard(
                            trip = trip,
                            isMergedRun = isMergedRun,
                            childCount = childCountByMaster[trip.id] ?: 0,
                            onClick = { onNavigateToTripDetail(trip.id) }
                        )
                    }
                }
            }
        }
    }

    if (showFillDialog) {
        FillMissingTripDialog(
            onDismiss = { showFillDialog = false },
            onSave = { showFillDialog = false }
        )
    }
}

@Composable
private fun TripLedgerCard(
    trip: TripEntity,
    isMergedRun: Boolean,
    childCount: Int,
    onClick: () -> Unit
) {
    val odoLine = remember(trip.startOdometerKm, trip.endOdometerKm) {
        formatOdoLine(trip.startOdometerKm, trip.endOdometerKm)
    }
    val title = if (isMergedRun) "Merged Run" else trip.title

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("trip_ledger_card_${trip.id}"),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = DarkSurface),
        border = if (isMergedRun) {
            androidx.compose.foundation.BorderStroke(1.dp, CyberCyan.copy(alpha = 0.4f))
        } else {
            null
        }
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(
                        imageVector = if (isMergedRun) Icons.Default.Merge else Icons.Default.Route,
                        contentDescription = null,
                        tint = CyberCyan,
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            text = "ID: ${trip.id} • ${trip.vehicleName}",
                            fontSize = 11.sp,
                            color = TextSecondaryDark,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                if (isMergedRun) {
                    Surface(
                        color = CyberCyan.copy(alpha = 0.15f),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = "$childCount leg${if (childCount == 1) "" else "s"}",
                            color = CyberCyan,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // ODO line shown on EVERY trip card.
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = CyberCyan.copy(alpha = 0.08f)
            ) {
                Text(
                    text = odoLine,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = CyberCyan,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(10.dp)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${trip.durationSeconds / 60}m ${trip.durationSeconds % 60}s",
                    fontSize = 11.sp,
                    color = TextSecondaryDark
                )
                Text(
                    text = "Max ${trip.maxSpeedKmh.toInt()} km/h • ${trip.maxRpm.toInt()} rpm",
                    fontSize = 11.sp,
                    color = NeonEmerald,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = trip.startTimeUtc.take(10),
                    fontSize = 11.sp,
                    color = TextSecondaryDark,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

/**
 * Builds the per-card odometer delta line.
 * "ODO: Start X,XXX.X km → End X,XXX.X km (Δ +XX.X km)" — always present, even when
 * odometer data is missing (rendered with em-dashes).
 */
private fun formatOdoLine(startKm: Double?, endKm: Double?): String {
    return if (startKm != null && endKm != null) {
        val delta = endKm - startKm
        val sign = if (delta >= 0) "+" else "-"
        val abs = kotlin.math.abs(delta)
        "ODO: Start ${String.format(Locale.US, "%,.1f", startKm)} km → End ${String.format(Locale.US, "%,.1f", endKm)} km (Δ $sign${String.format(Locale.US, "%,.1f", abs)} km)"
    } else {
        "ODO: Start — km → End — km (Δ —)"
    }
}
