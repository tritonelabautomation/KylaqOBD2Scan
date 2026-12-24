package com.example.ui.components

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.di.AppContainer
import com.example.ui.theme.ElectricAmber
import com.example.ui.theme.TextSecondaryDark
import kotlinx.coroutines.delay

/** TEST card: which JK Tyre / Treel sensors this phone hears, and what they send. */
@Composable
fun TyreSensorCard() {
    val scanner = AppContainer.tyreSensorScanner
    val state by scanner.state.collectAsState()
    val now by produceState(SystemClock.elapsedRealtime(), state.running) {
        while (state.running) { value = SystemClock.elapsedRealtime(); delay(1000) }
    }

    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Tyre sensors (test)", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "Listens for JK Tyre / Treel sensors until you stop it or the app is closed. Shows the values only, nothing is saved. " +
                    "Parked sensors may send only every few minutes.",
                fontSize = 12.sp, color = TextSecondaryDark
            )
            state.problem?.let { Text(it, fontSize = 12.sp, color = ElectricAmber) }
            if (state.running && state.sensors.isEmpty()) Text("Listening\u2026 no sensor heard yet", fontSize = 13.sp, color = ElectricAmber)
            state.sensors.values.sortedBy { it.reading.sensorId }.forEach { s ->
                val r = s.reading
                Text("${r.sensorId}:  ${r.psi} psi,  ${r.celsius?.let { "$it \u00b0C" } ?: "no temperature"}", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                val every = if (s.count > 1) ", about every ${(s.lastMs - s.firstMs) / 1000 / (s.count - 1)} s" else ""
                Text(
                    "heard ${maxOf(0, now - s.lastMs) / 1000} s ago, ${s.count} times$every, signal ${s.rssi} dBm",
                    fontSize = 11.sp, color = TextSecondaryDark
                )
            }
            Button(onClick = { if (state.running) scanner.stop() else scanner.start() }, modifier = Modifier.fillMaxWidth()) {
                Text(if (state.running) "Stop listening" else "Start listening")
            }
        }
    }
}
