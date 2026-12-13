package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.ui.theme.*

/**
 * Dialog used to back-fill a trip / service entry that was not auto-recorded.
 *
 * Tabs:
 *   • Drive Log        – start / end odometer, distance
 *   • 🛠️ Service / Bay Run – Pollen filter task tagging, invoice cost, PDF bill picker
 *   • Fuel             – fuel litres & cost
 *
 * The "Sport (S)" toggle previously wrapped its label vertically inside a narrow button. The label
 * is now forced onto a single line (maxLines = 1, softWrap = false) so it never wraps.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FillMissingTripDialog(
    onDismiss: () -> Unit,
    onSave: (FillMissingTripResult) -> Unit = {}
) {
    var selectedTab by remember { mutableStateOf(0) }
    val context = LocalContext.current

    // Drive Log state
    var startOdo by remember { mutableStateOf("") }
    var endOdo by remember { mutableStateOf("") }

    // Service / Bay Run state
    var pollenFilter by remember { mutableStateOf(false) }
    var invoiceCost by remember { mutableStateOf("") }
    var pdfUri by remember { mutableStateOf<Uri?>(null) }

    // Fuel state
    var fuelLiters by remember { mutableStateOf("") }
    var fuelCost by remember { mutableStateOf("") }

    // Sport mode toggle (single-line, never wraps)
    var sportMode by remember { mutableStateOf(false) }

    val pdfPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            pdfUri = it
            try {
                context.contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
                // Some providers do not support persistable permissions; ignore.
            }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = DarkSurface)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Fill Missing Trip",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = TextSecondaryDark)
                    }
                }

                // Tabs
                TabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = DarkSurface,
                    contentColor = CyberCyan
                ) {
                    Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }) { Text("Drive Log", fontSize = 12.sp) }
                    Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }) { Text("🛠️ Service / Bay Run", fontSize = 12.sp) }
                    Tab(selected = selectedTab == 2, onClick = { selectedTab = 2 }) { Text("Fuel", fontSize = 12.sp) }
                }

                // Content
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    when (selectedTab) {
                        0 -> DriveLogTab(
                            startOdo = startOdo,
                            endOdo = endOdo,
                            sportMode = sportMode,
                            onStartOdoChange = { startOdo = it },
                            onEndOdoChange = { endOdo = it },
                            onSportModeChange = { sportMode = it }
                        )
                        1 -> ServiceBayRunTab(
                            pollenFilter = pollenFilter,
                            invoiceCost = invoiceCost,
                            pdfUri = pdfUri,
                            onPollenFilterChange = { pollenFilter = it },
                            onInvoiceCostChange = { invoiceCost = it },
                            onPickPdf = { pdfPicker.launch(arrayOf("application/pdf")) }
                        )
                        2 -> FuelTab(
                            fuelLiters = fuelLiters,
                            fuelCost = fuelCost,
                            onFuelLitersChange = { fuelLiters = it },
                            onFuelCostChange = { fuelCost = it }
                        )
                    }
                }

                // Footer actions
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondaryDark) }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = {
                            onSave(
                                FillMissingTripResult(
                                    startOdoKm = startOdo.toDoubleOrNull(),
                                    endOdoKm = endOdo.toDoubleOrNull(),
                                    pollenFilter = pollenFilter,
                                    invoiceCostInr = invoiceCost.toDoubleOrNull(),
                                    billPdfUri = pdfUri,
                                    fuelLiters = fuelLiters.toDoubleOrNull(),
                                    fuelCostInr = fuelCost.toDoubleOrNull(),
                                    sportMode = sportMode
                                )
                            )
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = CyberCyan),
                        contentPadding = PaddingValues(horizontal = 20.dp)
                    ) {
                        Text("Save Entry", color = Color.Black, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun DriveLogTab(
    startOdo: String,
    endOdo: String,
    sportMode: Boolean,
    onStartOdoChange: (String) -> Unit,
    onEndOdoChange: (String) -> Unit,
    onSportModeChange: (Boolean) -> Unit
) {
    LabelledField(value = startOdo, onValueChange = onStartOdoChange, label = "Start Odometer (km)")
    LabelledField(value = endOdo, onValueChange = onEndOdoChange, label = "End Odometer (km)")

    // Sport (S) toggle — single line, never wraps vertically.
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Button(
            onClick = { onSportModeChange(!sportMode) },
            modifier = Modifier.height(36.dp),
            contentPadding = PaddingValues(horizontal = 12.dp),
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (sportMode) CyberCyan else DarkCanvas
            )
        ) {
            Text(
                text = "Sport (S)",
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Visible,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = if (sportMode) Color.Black else Color.White
            )
        }
        Text(
            text = if (sportMode) "Sport mode tagged" else "Standard mode",
            fontSize = 12.sp,
            color = TextSecondaryDark
        )
    }
}

@Composable
private fun ServiceBayRunTab(
    pollenFilter: Boolean,
    invoiceCost: String,
    pdfUri: Uri?,
    onPollenFilterChange: (Boolean) -> Unit,
    onInvoiceCostChange: (String) -> Unit,
    onPickPdf: () -> Unit
) {
    // Pollen filter task tagging
    Surface(
        modifier = Modifier.fillMaxWidth().clickable { onPollenFilterChange(!pollenFilter) },
        shape = RoundedCornerShape(10.dp),
        color = DarkCanvas
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Checkbox(
                checked = pollenFilter,
                onCheckedChange = onPollenFilterChange,
                colors = CheckboxDefaults.colors(checkedColor = CyberCyan)
            )
            Column {
                Text("Pollen Filter", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text("Tag cabin air / pollen filter replacement task", fontSize = 11.sp, color = TextSecondaryDark)
            }
        }
    }

    // Invoice cost field
    OutlinedTextField(
        value = invoiceCost,
        onValueChange = onInvoiceCostChange,
        label = { Text("Invoice Cost (₹)") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        leadingIcon = { Icon(Icons.Default.ReceiptLong, contentDescription = null, tint = ElectricAmber) },
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = CyberCyan,
            unfocusedBorderColor = DarkBorder,
            cursorColor = CyberCyan
        )
    )

    // PDF bill picker
    OutlinedButton(
        onClick = onPickPdf,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(10.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, CyberCyan.copy(alpha = 0.5f)),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = CyberCyan)
    ) {
        Icon(Icons.Default.PictureAsPdf, contentDescription = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = pdfUri?.lastPathSegment ?: "Attach PDF Bill",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun FuelTab(
    fuelLiters: String,
    fuelCost: String,
    onFuelLitersChange: (String) -> Unit,
    onFuelCostChange: (String) -> Unit
) {
    LabelledField(value = fuelLiters, onValueChange = onFuelLitersChange, label = "Fuel Dispensed (L)")
    LabelledField(value = fuelCost, onValueChange = onFuelCostChange, label = "Fuel Cost (₹)")
}

@Composable
private fun LabelledField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = CyberCyan,
            unfocusedBorderColor = DarkBorder,
            cursorColor = CyberCyan
        )
    )
}

/**
 * Result payload returned by [FillMissingTripDialog] when the user saves an entry.
 */
data class FillMissingTripResult(
    val startOdoKm: Double? = null,
    val endOdoKm: Double? = null,
    val pollenFilter: Boolean = false,
    val invoiceCostInr: Double? = null,
    val billPdfUri: Uri? = null,
    val fuelLiters: Double? = null,
    val fuelCostInr: Double? = null,
    val sportMode: Boolean = false
)
