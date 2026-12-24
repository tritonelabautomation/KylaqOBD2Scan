package com.example.ui.components

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.di.AppContainer
import com.example.tyre.TyrePosition
import com.example.ui.theme.ElectricAmber
import com.example.ui.theme.TextSecondaryDark
import kotlinx.coroutines.delay

/** Which JK Tyre / Treel sensors this phone hears, where each one sits, and whether trips save them. */
@Composable
fun TyreSensorCard() {
    val scanner = AppContainer.tyreSensorScanner
    val settings = AppContainer.settingsRepository
    val state by scanner.state.collectAsState()
    val positions by settings.tyrePositions.collectAsState()
    val save by settings.saveTyreData.collectAsState()
    val now by produceState(SystemClock.elapsedRealtime(), state.running) {
        while (state.running) { value = SystemClock.elapsedRealtime(); delay(1000) }
    }

    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Tyre sensors", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "Listens for JK Tyre / Treel sensors until you stop it or the app is closed. Set the place of each sensor, and change it after a tyre rotation. " +
                    "Parked sensors may send only every few minutes.",
                fontSize = 12.sp, color = TextSecondaryDark
            )
            state.problem?.let { Text(it, fontSize = 12.sp, color = ElectricAmber) }
            if (state.running && state.sensors.isEmpty()) Text("Listening\u2026 no sensor heard yet", fontSize = 13.sp, color = ElectricAmber)
            (state.sensors.keys + positions.keys).sortedWith(compareBy({ positions[it]?.ordinal ?: Int.MAX_VALUE }, { it })).forEach { id ->
                PositionPicker(id, positions[id]) { settings.setTyrePosition(id, it) }
                val s = state.sensors[id] ?: return@forEach
                val r = s.reading
                Text("${r.psi} psi,  ${r.celsius?.let { "$it \u00b0C" } ?: "no temperature"}", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                val every = if (s.count > 1) ", about every ${(s.lastMs - s.firstMs) / 1000 / (s.count - 1)} s" else ""
                Text(
                    "heard ${maxOf(0, now - s.lastMs) / 1000} s ago, ${s.count} times$every" + if (s.rssi == NO_RSSI) "" else ", signal ${s.rssi} dBm",
                    fontSize = 11.sp, color = TextSecondaryDark
                )
            }
            Button(onClick = { if (state.running) scanner.stop() else scanner.start() }, modifier = Modifier.fillMaxWidth()) {
                Text(if (state.running) "Stop listening" else "Start listening")
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Save tyre data during trips", fontSize = 14.sp)
                    Text(
                        "Listens by itself while a trip is recorded and saves the values in a separate file of that trip. " +
                            "Your OBD adapter uses the same Bluetooth radio, so check with a trip check that readings are not slower.",
                        fontSize = 12.sp, color = TextSecondaryDark
                    )
                }
                Switch(checked = save, onCheckedChange = { settings.setSaveTyreData(it) })
            }
        }
    }
}

/** Android's value for "signal strength not known". */
private const val NO_RSSI = 127

@Composable
private fun PositionPicker(sensorId: String, position: TyrePosition?, onPick: (TyrePosition?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Sensor $sensorId", fontSize = 13.sp)
        Box {
            OutlinedButton(onClick = { open = true }) { Text(position?.label ?: "Set place") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                TyrePosition.entries.forEach { p -> DropdownMenuItem(text = { Text(p.label) }, onClick = { open = false; onPick(p) }) }
                DropdownMenuItem(text = { Text("No place") }, onClick = { open = false; onPick(null) })
            }
        }
    }
}
