package com.example.ui.components

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.di.AppContainer
import com.example.ui.theme.ElectricAmber
import com.example.ui.theme.NeonEmerald
import com.example.ui.theme.TextSecondaryDark
import kotlinx.coroutines.launch

/** Result of the automatic trip check, and the only place from which a report is sent by hand. */
@Composable
fun TripCheckCard() {
    val runner = AppContainer.tripCheckRunner
    val settings = AppContainer.settingsRepository
    val state by runner.state.collectAsState()
    val autoSend by settings.tripCheckAutoSend.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var report by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Trip check", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "Checks every saved trip for cut-off files, missing or doubled readings, slow logging and implausible fuel or distance.",
                fontSize = 12.sp, color = TextSecondaryDark
            )
            val bad = state.withProblems
            Text(
                when {
                    state.running -> "Checking\u2026"
                    state.results.isEmpty() -> "Not checked yet"
                    bad.isEmpty() -> "${state.results.size} trips checked, no problems found"
                    else -> "${state.results.size} trips checked, ${bad.size} with problems"
                },
                fontSize = 13.sp, fontWeight = FontWeight.Bold,
                color = if (bad.isEmpty() && state.results.isNotEmpty()) NeonEmerald else ElectricAmber
            )
            bad.take(5).forEach { Text("${it.tripId}: ${it.problems.joinToString("; ")}", fontSize = 11.sp, color = TextSecondaryDark) }
            if (bad.size > 5) Text("and ${bad.size - 5} more in the report", fontSize = 11.sp, color = TextSecondaryDark)
            message?.let { Text(it, fontSize = 12.sp, color = ElectricAmber) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { runner.requestCheck(0L) }, enabled = !state.running, modifier = Modifier.weight(1f)) { Text("Check now") }
                OutlinedButton(
                    onClick = { report = runner.report() },
                    enabled = !state.running && state.unsent > 0, modifier = Modifier.weight(1f)
                ) { Text("Read and send") }
            }
            if (state.doubled.isNotEmpty()) {
                OutlinedButton(onClick = { confirmRemove = true }, enabled = !state.running && !removing, modifier = Modifier.fillMaxWidth()) {
                    Text(if (removing) "Removing\u2026" else "Remove doubled rows (${state.doubled.size} trips)")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Send new problems automatically to GitHub Issues (public)",
                    fontSize = 12.sp, color = TextSecondaryDark, modifier = Modifier.weight(1f)
                )
                Switch(checked = autoSend, onCheckedChange = { settings.setTripCheckAutoSend(it) })
            }
        }
    }

    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove doubled rows?") },
            text = { Text("${state.doubled.size} trips hold the same readings more than once in the app's database. One copy of every reading is kept, with its altitude. Trip files and notes are not changed.") },
            confirmButton = { TextButton(onClick = {
                confirmRemove = false
                removing = true
                scope.launch { try { message = runner.removeDoubledRows() } finally { removing = false } }
            }) { Text("REMOVE COPIES") } },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("CANCEL") } }
        )
    }

    report?.let { text ->
        AlertDialog(
            onDismissRequest = { report = null },
            title = { Text("SEND makes this text public") },
            text = {
                Text(
                    text, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    report = null
                    scope.launch { message = runner.send()?.let { "Not sent: $it." } ?: "Report sent." }
                }) { Text("SEND") }
            },
            dismissButton = {
                // Works without a GitHub key: the owner picks the app and the receiver.
                TextButton(onClick = {
                    val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    context.startActivity(Intent.createChooser(share, "Share trip check report"))
                }) { Text("SHARE") }
                TextButton(onClick = { report = null }) { Text("CANCEL") }
            }
        )
    }
}
