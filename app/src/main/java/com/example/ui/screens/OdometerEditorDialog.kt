package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.data.ServiceInspectionRules
import java.util.Locale

@Composable
fun OdometerEditorDialog(
    startOdometerKm: Double?,
    endOdometerKm: Double?,
    onDismiss: () -> Unit,
    onSave: (Double?, Double?) -> Unit
) {
    var startText by remember(startOdometerKm) { mutableStateOf(startOdometerKm?.toString().orEmpty()) }
    var endText by remember(endOdometerKm) { mutableStateOf(endOdometerKm?.toString().orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }

    fun parse(text: String): Double? = if (text.isBlank()) null else text.trim().toDoubleOrNull()
    fun validField(text: String): Boolean {
        if (text.isBlank()) return true
        val value = parse(text) ?: return false
        return value.isFinite() && value in 0.0..ServiceInspectionRules.MAX_ODOMETER_KM.toDouble()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cluster odometer readings") },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Enter the instrument-cluster readings in kilometres. Leave a value blank if it was not recorded; the app will show -- rather than inventing a reading.")
                OutlinedTextField(
                    value = startText,
                    onValueChange = { startText = it; error = null },
                    label = { Text("Start (km)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = endText,
                    onValueChange = { endText = it; error = null },
                    label = { Text("End (km)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                error?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val start = parse(startText)
                val end = parse(endText)
                when {
                    !validField(startText) || !validField(endText) -> error = "Use a valid odometer value from 0 to ${String.format(Locale.US, "%,d", ServiceInspectionRules.MAX_ODOMETER_KM)} km."
                    start != null && end != null && end < start -> error = "End reading cannot be lower than the start reading."
                    else -> onSave(start, end)
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
