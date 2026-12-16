package com.example.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.TripListItem
import com.example.data.TripPresentation
import com.example.ui.theme.CyberCyan
import com.example.ui.theme.NeonEmerald
import com.example.ui.theme.WarningRed
import java.io.File

@Composable
fun TripHistoryItemCard(
    item: TripListItem,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onShare: (File, String) -> Unit = { _, _ -> }
) {
    val recording = item.recording
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text("${item.vehicle} · ${item.startTimeUtc.take(19).replace("T", " ")}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (recording != null) {
                    IconButton(onClick = onRename, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Default.Edit, contentDescription = "Rename trip")
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = "Delete trip", tint = WarningRed)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Start ${TripPresentation.formatOdometer(item.startOdometerKm)}", fontSize = 12.sp)
                Text("End ${TripPresentation.formatOdometer(item.endOdometerKm)}", fontSize = 12.sp)
                Text(TripPresentation.formatOdometerDelta(item.startOdometerKm, item.endOdometerKm),
                    fontSize = 12.sp, color = NeonEmerald)
            }
            if (item.legCount > 1) {
                Text("${item.legCount} consolidated legs", fontSize = 11.sp, color = CyberCyan, fontWeight = FontWeight.Bold)
            }
            if (recording != null) {
                Text("${recording.transactionCount} transactions", fontSize = 11.sp,
                    color = NeonEmerald, fontFamily = FontFamily.Monospace)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    recording.zipFile?.takeIf { it.exists() }?.let { file ->
                        TextButton(onClick = { onShare(file, "application/zip") }) { Text("ZIP", fontSize = 10.sp) }
                    }
                    if (recording.transactionCsvFile.exists()) TextButton(onClick = { onShare(recording.transactionCsvFile, "text/csv") }) { Text("TX CSV", fontSize = 10.sp) }
                    if (recording.samplesCsvFile.exists()) TextButton(onClick = { onShare(recording.samplesCsvFile, "text/csv") }) { Text("Samples", fontSize = 10.sp) }
                    if (recording.jsonFile.exists()) TextButton(onClick = { onShare(recording.jsonFile, "application/json") }) { Text("JSON", fontSize = 10.sp) }
                }
            } else {
                Text("Room trip · diagnostic files unavailable", fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
