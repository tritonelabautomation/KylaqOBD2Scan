package com.example.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.catalog.CatalogRepository
import com.example.data.catalog.CatalogVariantDetails
import com.example.data.db.entities.ServiceRecordEntity
import com.example.data.db.entities.VehicleEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.example.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VehicleProfileScreen(
    vehicle: VehicleEntity?,
    catalogRepository: CatalogRepository,
    onBack: () -> Unit,
    onNavigateToDtc: () -> Unit,
    onNavigateToPidScanner: () -> Unit = {},
    serviceRecords: List<ServiceRecordEntity> = emptyList(),
    onSaveServiceRecord: (String, String, Int?) -> Unit = { _, _, _ -> }
) {
    var showServiceLogDialog by remember { mutableStateOf(false) }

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
                    

                    val engineName = variantDetails?.engine?.let { "${it.name} (${it.displacementCc ?: "?"} cc)" } ?: "Unknown"
                    val transName = variantDetails?.transmission?.let { "${it.name} (${it.type ?: "?"})" } ?: "Unknown"
                    val fuelName = variantDetails?.engine?.fuelType ?: "Unknown"

                    ProfileDetailRow("Engine", engineName)
                    ProfileDetailRow("Transmission", transName)
                    ProfileDetailRow("Fuel Type", fuelName)

                    ProfileDetailRow("Mileage", vehicle.odometerKm?.let { "$it km" } ?: "Not recorded")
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
                    
                    ProfileDetailRow("Overall Health", "Unknown (Scan Required)")
                    ProfileDetailRow("Last Scan", "Never")
                    ProfileDetailRow("Active DTCs", "Unknown")
                    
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

            // Let owners record arbitrary maintenance and accessory work, not only catalog tasks.
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                colors = CardDefaults.cardColors(containerColor = DarkSurface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Service & upgrades", color = TextPrimaryDark, style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { showServiceLogDialog = true }) { Text("＋ Log work", color = CyberCyan) }
                    }
                    Divider(color = DarkBorder, modifier = Modifier.padding(bottom = 8.dp))
                    if (serviceRecords.isEmpty()) {
                        Text("No service or upgrade records yet.", color = TextSecondaryDark)
                    } else {
                        serviceRecords.forEachIndexed { index, record ->
                            if (index > 0) Divider(color = DarkBorder.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
                            Text(record.title, color = TextPrimaryDark, fontWeight = FontWeight.SemiBold)
                            Text(
                                record.dateString + (record.mileage?.let { " · $it km" } ?: ""),
                                color = TextSecondaryDark,
                                fontSize = 12.sp
                            )
                            if (record.description.isNotBlank()) {
                                Text(record.description, color = TextSecondaryDark, modifier = Modifier.padding(top = 4.dp))
                            }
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
                    
                    ProfileDetailRow("Avg Fuel Economy", "Not enough data")
                    ProfileDetailRow("Next Maintenance", "Not set")
                }
            }
        }
    }

    if (showServiceLogDialog && vehicle != null) {
        CustomServiceRecordDialog(
            initialMileage = vehicle.odometerKm,
            onDismiss = { showServiceLogDialog = false },
            onSave = { title, description, mileage ->
                onSaveServiceRecord(title, description, mileage)
                showServiceLogDialog = false
            }
        )
    }
}

@Composable
private fun CustomServiceRecordDialog(
    initialMileage: Int?,
    onDismiss: () -> Unit,
    onSave: (String, String, Int?) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var mileageText by remember(initialMileage) { mutableStateOf(initialMileage?.toString().orEmpty()) }
    var titleError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Log service or upgrade") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Add any custom work or part, even if it is not listed in a service plan.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondaryDark
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; titleError = false },
                    label = { Text("Custom item / work done *") },
                    placeholder = { Text("Rear spoiler and fins installation") },
                    singleLine = true,
                    isError = titleError,
                    supportingText = { if (titleError) Text("Enter the work or item") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Parts used / details (optional)") },
                    placeholder = { Text("Brand, parts, workshop, or notes") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = mileageText,
                    onValueChange = { mileageText = it.filter(Char::isDigit) },
                    label = { Text("Odometer (km, optional)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Date: ${SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date())}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondaryDark
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val trimmedTitle = title.trim()
                if (trimmedTitle.isEmpty()) titleError = true
                else onSave(trimmedTitle, description.trim(), mileageText.toIntOrNull())
            }) { Text("Save", color = CyberCyan) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        containerColor = DarkSurface,
        titleContentColor = TextPrimaryDark,
        textContentColor = TextSecondaryDark
    )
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
