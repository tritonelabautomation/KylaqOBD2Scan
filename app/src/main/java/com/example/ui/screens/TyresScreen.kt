package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.example.di.AppContainer
import com.example.tyre.TyrePosition
import com.example.tyre.TyreSensorScanner
import com.example.tyre.TyreSensorScanner.Sensor
import com.example.ui.theme.DarkBorder
import com.example.ui.theme.DarkSurfaceElevated
import com.example.ui.theme.ElectricAmber
import com.example.ui.theme.NeonEmerald
import com.example.ui.theme.TextMutedDark
import com.example.ui.theme.TextPrimaryDark
import com.example.ui.theme.TextSecondaryDark
import kotlinx.coroutines.delay

/** The car from above with the last known pressure and temperature of every tyre. Listens while it is open. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TyresScreen(onBack: () -> Unit) {
    val scanner = AppContainer.tyreSensorScanner
    val settings = AppContainer.settingsRepository
    val state by scanner.state.collectAsState()
    val places by settings.tyrePositions.collectAsState()
    val save by settings.saveTyreData.collectAsState()
    val recording by AppContainer.recordingManager.isRecording.collectAsState()
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(1000); value = System.currentTimeMillis() } }

    // Not during a trip: listening shares the radio with the OBD adapter, and only the switch below may allow that.
    LifecycleStartEffect(recording) {
        if (!recording) scanner.start(TyreSensorScanner.Use.SCREEN)
        onStopOrDispose { scanner.stop(TyreSensorScanner.Use.SCREEN) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Tyres") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
        )
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val problem = state.problem
            Text(
                when {
                    problem != null -> problem
                    state.running -> "Listening. Parked sensors may send only every few minutes."
                    recording -> "A trip is being recorded, so the app does not listen now. These are the last known values."
                    else -> "These are the last known values."
                },
                fontSize = 12.sp, color = if (problem != null) ElectricAmber else TextSecondaryDark
            )
            if (problem != null && !recording) {
                OutlinedButton(onClick = { scanner.start(TyreSensorScanner.Use.SCREEN) }) { Text("Try again") }
            }
            TyreCarPicture(
                places.entries.mapNotNull { (id, place) -> state.sensors[id]?.let { place to it } }.toMap(), now
            )
            HorizontalDivider(color = DarkBorder)
            Text("Place of each sensor", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text("Change it after a tyre rotation. Sensors without a place are not saved with trips, they may belong to another car.", fontSize = 12.sp, color = TextSecondaryDark)
            (places.keys + state.sensors.keys).sortedWith(compareBy({ places[it]?.ordinal ?: Int.MAX_VALUE }, { it })).forEach { id ->
                PlacePicker(id, state.sensors[id], places[id]) { settings.setTyrePosition(id, it) }
            }
            HorizontalDivider(color = DarkBorder)
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Save tyre data during trips", fontSize = 14.sp)
                    Text(
                        "Listens by itself while a trip is recorded and saves the values in a separate file of that trip. " +
                            "Your OBD adapter uses the same Bluetooth radio, so OBD readings could become slower.",
                        fontSize = 12.sp, color = TextSecondaryDark
                    )
                }
                Switch(checked = save, onCheckedChange = { settings.setSaveTyreData(it) })
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
fun TyreCarPicture(tyres: Map<TyrePosition, Sensor>, nowMs: Long) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth().height(380.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(modifier = Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
                TyreBox(TyrePosition.FRONT_LEFT, tyres, nowMs)
                TyreBox(TyrePosition.REAR_LEFT, tyres, nowMs)
            }
            Canvas(modifier = Modifier.weight(1.1f).fillMaxHeight()) { drawCar { colorOf(tyres[it], nowMs) } }
            Column(modifier = Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
                TyreBox(TyrePosition.FRONT_RIGHT, tyres, nowMs)
                TyreBox(TyrePosition.REAR_RIGHT, tyres, nowMs)
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Box(modifier = Modifier.width(120.dp)) { TyreBox(TyrePosition.SPARE, tyres, nowMs) }
    }
}

@Composable
private fun TyreBox(place: TyrePosition, tyres: Map<TyrePosition, Sensor>, nowMs: Long) {
    val s = tyres[place]
    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = DarkSurfaceElevated, contentColor = TextPrimaryDark,
            border = BorderStroke(1.dp, colorOf(s, nowMs))
        ) {
            Column(modifier = Modifier.padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(place.label, fontSize = 13.sp)
                Text(s?.let { "${it.reading.psi} psi" } ?: "\u2013 psi", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(s?.reading?.celsius?.let { "$it \u00b0C" } ?: "\u2013 \u00b0C", fontSize = 16.sp)
            }
        }
        Text(s?.let { ageText(nowMs - it.heardAtMs) } ?: "not heard yet", fontSize = 11.sp, color = TextSecondaryDark, textAlign = TextAlign.Center)
    }
}

/** Shows only how fresh a value is. It does not judge the pressure. */
private fun colorOf(s: Sensor?, nowMs: Long): Color = when {
    s == null -> TextMutedDark
    nowMs - s.heardAtMs > OLD_MS -> ElectricAmber
    else -> NeonEmerald
}

private const val OLD_MS = 60 * 60_000L

fun ageText(ms: Long): String {
    val s = maxOf(0, ms) / 1000
    return when {
        s < 60 -> "$s s ago"
        s < 3600 -> "${s / 60} min ago"
        s < 48 * 3600 -> "${s / 3600} h ago"
        else -> "${s / 86400} days ago"
    }
}

private fun DrawScope.drawCar(color: (TyrePosition) -> Color) {
    val w = size.width
    val h = size.height
    val line = Stroke(1.5.dp.toPx())
    val body = Color(0xFFB0BEC5)
    val left = w * 0.14f
    val right = w * 0.86f
    fun shape(vararg p: Pair<Float, Float>) = Path().apply {
        p.forEachIndexed { i, (x, y) -> if (i == 0) moveTo(x * w, y * h) else lineTo(x * w, y * h) }
        close()
    }
    fun wheel(place: TyrePosition, x: Float, y: Float) =
        drawRoundRect(color(place), Offset(x - w * 0.05f, y * h), Size(w * 0.10f, h * 0.17f), CornerRadius(w * 0.04f))
    wheel(TyrePosition.FRONT_LEFT, left, 0.14f)
    wheel(TyrePosition.FRONT_RIGHT, right, 0.14f)
    wheel(TyrePosition.REAR_LEFT, left, 0.69f)
    wheel(TyrePosition.REAR_RIGHT, right, 0.69f)
    drawRoundRect(color(TyrePosition.SPARE), Offset(w * 0.35f, h * 0.965f), Size(w * 0.30f, h * 0.03f), CornerRadius(w * 0.02f))

    drawRoundRect(DarkSurfaceElevated, Offset(left, h * 0.03f), Size(right - left, h * 0.93f), CornerRadius(w * 0.22f, h * 0.10f))
    drawRoundRect(body, Offset(left, h * 0.03f), Size(right - left, h * 0.93f), CornerRadius(w * 0.22f, h * 0.10f), line)
    drawPath(shape(0.24f to 0.33f, 0.76f to 0.33f, 0.70f to 0.43f, 0.30f to 0.43f), body, style = line) // windscreen
    drawPath(shape(0.30f to 0.80f, 0.70f to 0.80f, 0.75f to 0.87f, 0.25f to 0.87f), body, style = line) // rear window
    drawPath(shape(0.22f to 0.37f, 0.27f to 0.45f, 0.27f to 0.78f, 0.22f to 0.84f), body, style = line) // side windows
    drawPath(shape(0.78f to 0.37f, 0.73f to 0.45f, 0.73f to 0.78f, 0.78f to 0.84f), body, style = line)
    drawLine(body, Offset(w * 0.34f, h * 0.07f), Offset(w * 0.30f, h * 0.30f), line.width) // bonnet
    drawLine(body, Offset(w * 0.66f, h * 0.07f), Offset(w * 0.70f, h * 0.30f), line.width)
    drawPath(shape(0.14f to 0.36f, 0.04f to 0.38f, 0.05f to 0.40f, 0.14f to 0.39f), body, style = line) // mirrors
    drawPath(shape(0.86f to 0.36f, 0.96f to 0.38f, 0.95f to 0.40f, 0.86f to 0.39f), body, style = line)
}

@Composable
private fun PlacePicker(sensorId: String, sensor: Sensor?, place: TyrePosition?, onPick: (TyrePosition?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Sensor $sensorId" + (sensor?.let { ",  ${it.reading.psi} psi" } ?: ""), fontSize = 13.sp)
        Box {
            OutlinedButton(onClick = { open = true }) { Text(place?.label ?: "Set place") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                TyrePosition.entries.forEach { p -> DropdownMenuItem(text = { Text(p.label) }, onClick = { open = false; onPick(p) }) }
                DropdownMenuItem(text = { Text("No place") }, onClick = { open = false; onPick(null) })
            }
        }
    }
}
