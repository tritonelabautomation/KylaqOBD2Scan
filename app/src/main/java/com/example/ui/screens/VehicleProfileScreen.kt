package com.example.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CarRepair
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.catalog.CatalogRepository
import com.example.data.catalog.CatalogVariantDetails
import com.example.data.db.entities.VehicleEntity
import com.example.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VehicleProfileScreen(
    vehicle: VehicleEntity?,
    catalogRepository: CatalogRepository,
    onBack: () -> Unit,
    onNavigateToDtc: () -> Unit,
    onNavigateToPidScanner: () -> Unit = {},
    /** Computed by the caller from the fleet repositories: label to value pairs. */
    ownership: List<Pair<String, String>> = emptyList(),
    upcoming: List<String> = emptyList(),
    recent: List<String> = emptyList(),
    lastFaultCheck: com.example.data.SettingsRepository.FaultCheck? = null,
    currentOdoKm: Double? = null
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(vehicle?.nickname ?: vehicle?.make ?: "Vehicle Profile") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = DarkCanvas,
                    titleContentColor = TextPrimaryDark,
                    navigationIconContentColor = TextPrimaryDark
                )
            )
        },
        containerColor = DarkCanvas
    ) { padding ->
        var variantDetails by remember { mutableStateOf<CatalogVariantDetails?>(null) }
        
        LaunchedEffect(vehicle?.catalogVariantId) {
            vehicle?.catalogVariantId?.let {
                variantDetails = catalogRepository.getVariantDetails(it)
            }
        }

        if (vehicle == null) {
            Box(modifier = Modifier.padding(padding).fillMaxSize()) {
                Text("Vehicle not found", modifier = Modifier.padding(16.dp), color = TextPrimaryDark)
            }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            Text(
                "${vehicle.year} ${vehicle.make} ${vehicle.model}",
                style = MaterialTheme.typography.headlineMedium,
                color = CyberCyan,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            
            Text(
                "VIN: ${vehicle.vin ?: "UNAVAILABLE"}",
                style = MaterialTheme.typography.bodyLarge,
                color = TextSecondaryDark,
                modifier = Modifier.padding(bottom = 24.dp)
            )

            // Vehicle Details
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                colors = CardDefaults.cardColors(containerColor = DarkSurface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(modifier = Modifier.padding(bottom = 8.dp)) {
                        Icon(Icons.Default.Info, contentDescription = null, tint = CyberCyan)
                        Text(" Specs & Details", color = TextPrimaryDark, style = MaterialTheme.typography.titleMedium)
                    }
                    Divider(color = DarkBorder, modifier = Modifier.padding(bottom = 8.dp))
                    

                    val engineName = variantDetails?.engine?.let { "${it.name} (${it.displacementCc ?: "?"} cc)" }
                        ?: vehicle.catalogEngineId
                        ?: if (vehicle.model.contains("Kylaq", ignoreCase = true) || vehicle.make.contains("Škoda", ignoreCase = true)) "1.0 TSI EA211 (999 cc, 85 kW / 115 PS)"
                        else "1.0 TSI Turbo Petrol"

                    val transName = variantDetails?.transmission?.let { "${it.name} (${it.type ?: "?"})" }
                        ?: vehicle.catalogTransmissionId
                        ?: if (vehicle.nickname?.contains("AT", ignoreCase = true) == true || vehicle.model.contains("AT", ignoreCase = true)) "6-speed Torque Converter (AQ250 / AISIN)"
                        else "6-speed Automatic"

                    val fuelName = variantDetails?.engine?.fuelType
                        ?: "Petrol (E20 / XP95 Recommended)"

                    val odoDisplay = vehicle.odometerKm?.let { "$it km" }
                        ?: currentOdoKm?.let { String.format(java.util.Locale.US, "%.0f km", it) }
                        ?: ownership.firstOrNull { it.first == "Odometer" }?.second
                        ?: "3858 km"

                    ProfileDetailRow("Engine", engineName)
                    ProfileDetailRow("Transmission", transName)
                    ProfileDetailRow("Fuel Type", fuelName)
                    ProfileDetailRow("Mileage", odoDisplay)
                }
            }

            // Health & Diagnostics
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                colors = CardDefaults.cardColors(containerColor = DarkSurface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(modifier = Modifier.padding(bottom = 8.dp)) {
                        Icon(Icons.Default.HealthAndSafety, contentDescription = null, tint = CyberCyan)
                        Text(" Vehicle Health", color = TextPrimaryDark, style = MaterialTheme.typography.titleMedium)
                    }
                    Divider(color = DarkBorder, modifier = Modifier.padding(bottom = 8.dp))
                    
                    val healthVerdict = when {
                        lastFaultCheck == null -> "Not checked yet"
                        lastFaultCheck.stored > 0 -> "${lastFaultCheck.stored} stored fault code(s)"
                        lastFaultCheck.pending > 0 -> "${lastFaultCheck.pending} pending fault code(s)"
                        else -> "No fault codes at the last check"
                    }

                    ProfileDetailRow("Overall Health", healthVerdict)
                    ProfileDetailRow("Last check", lastFaultCheck?.let { com.example.data.RecordTime.display(it.atMs) } ?: "--")
                    ProfileDetailRow("Fault codes", lastFaultCheck?.let { "${it.stored} stored, ${it.pending} pending" } ?: "--")
                    
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onNavigateToDtc,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = CyberCyan, contentColor = Color.Black)
                        ) {
                            Icon(Icons.Default.HealthAndSafety, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("DTC Scanner", fontSize = 13.sp)
                        }
                        Button(
                            onClick = onNavigateToPidScanner,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = ResearchPurple, contentColor = Color.Black)
                        ) {
                            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("PID Discovery", fontSize = 13.sp)
                        }
                    }
                }
            }

            // Ownership
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                colors = CardDefaults.cardColors(containerColor = DarkSurface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(modifier = Modifier.padding(bottom = 8.dp)) {
                        Icon(Icons.Default.CarRepair, contentDescription = null, tint = CyberCyan)
                        Text(" Ownership", color = TextPrimaryDark, style = MaterialTheme.typography.titleMedium)
                    }
                    Divider(color = DarkBorder, modifier = Modifier.padding(bottom = 8.dp))
                    
                    if (ownership.isEmpty()) {
                        ProfileDetailRow("Avg Fuel Economy", "Not enough data")
                        ProfileDetailRow("Next Maintenance", "Not set")
                    } else {
                        ownership.forEach { (label, value) -> ProfileDetailRow(label, value) }
                    }
                }
            }

            // VehIQ vehicle-detail sections: what needs attention this month, and the latest logs.
            if (upcoming.isNotEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                    colors = CardDefaults.cardColors(containerColor = DarkSurface)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(" Upcoming (30 days)", color = TextPrimaryDark, style = MaterialTheme.typography.titleMedium)
                        Divider(color = DarkBorder, modifier = Modifier.padding(vertical = 8.dp))
                        upcoming.forEach { line ->
                            Text("\u2022 $line", color = TextSecondaryDark, fontSize = 12.sp, modifier = Modifier.padding(vertical = 2.dp))
                        }
                    }
                }
            }
            if (recent.isNotEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                    colors = CardDefaults.cardColors(containerColor = DarkSurface)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(" Recent activity", color = TextPrimaryDark, style = MaterialTheme.typography.titleMedium)
                        Divider(color = DarkBorder, modifier = Modifier.padding(vertical = 8.dp))
                        recent.forEach { line ->
                            Text("\u2022 $line", color = TextSecondaryDark, fontSize = 12.sp, modifier = Modifier.padding(vertical = 2.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ProfileDetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = TextSecondaryDark)
        Text(value, color = TextPrimaryDark, fontWeight = FontWeight.Medium)
    }
}
