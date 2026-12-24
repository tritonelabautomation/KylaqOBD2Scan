package com.example.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.tyre.TyreTripLog
import com.example.ui.theme.CyberCyan
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.TextSecondaryDark

/** Tyre pressure and temperature at the start and end of one trip. */
@Composable
fun TripTyreCard(tyres: List<TyreTripLog.Tyre>, tripStartMs: Long?) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = DarkSurface)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Tyres, start \u2192 end", color = CyberCyan, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            tyres.forEach { t ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(t.position?.label ?: "Sensor ${t.sensorId}", fontSize = 14.sp)
                    val warm = if (t.startCelsius != null) ",  ${t.startCelsius} \u2192 ${t.endCelsius} \u00b0C" else ""
                    Text("${t.first.psi} \u2192 ${t.last.psi} psi$warm", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                val late = tripStartMs?.let { (t.first.timeMs - it) / 60_000 } ?: 0
                if (late >= 3) Text("first heard $late min after the start, so already warmer", fontSize = 11.sp, color = TextSecondaryDark)
            }
            Text(
                "Compare trips by the start values: tyres warm up while driving and the pressure rises. One trip alone cannot show " +
                    "what the pressure did to km/L, because traffic, speed and AC change it more.",
                fontSize = 12.sp, color = TextSecondaryDark
            )
        }
    }
}
