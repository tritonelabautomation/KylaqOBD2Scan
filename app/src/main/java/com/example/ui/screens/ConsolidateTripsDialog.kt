package com.example.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.data.db.entities.TripEntity

@Composable
fun ConsolidateTripsDialog(
    candidates: List<TripEntity>,
    existingChildren: List<TripEntity>,
    onDismiss: () -> Unit,
    onSave: (selectedIds: List<String>, removedIds: List<String>) -> Unit
) {
    val selected = remember(existingChildren) {
        mutableStateListOf<String>().apply { addAll(existingChildren.map { it.id }) }
    }
    val existingIds = existingChildren.map { it.id }.toSet()
    val rows = (existingChildren + candidates.filterNot { it.id in existingIds }).sortedByDescending { it.startTimestamp }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Consolidate trip legs") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Text("Choose recordings that belong to this parent trip. Linked legs remain stored with all original samples and metrics, but are hidden from the top-level history.")
                rows.forEach { trip ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = trip.id in selected,
                            onCheckedChange = { checked ->
                                if (checked && trip.id !in selected) selected.add(trip.id)
                                else selected.remove(trip.id)
                            }
                        )
                        Column {
                            Text(trip.title)
                            Text(trip.startTimeUtc, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (rows.isEmpty()) Text("No other trips available.")
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(selected.toList(), (existingIds - selected.toSet()).toList()) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
