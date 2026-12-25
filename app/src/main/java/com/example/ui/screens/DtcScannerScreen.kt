package com.example.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.*
import com.example.ui.viewmodel.MainViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DtcScannerScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    val dtcs by viewModel.recordingManager.tripRepository.dtcRecordsFlow.collectAsState(initial = emptyList())
    val report by viewModel.faultCodeReport.collectAsState()
    val reading by viewModel.isReadingFaultCodes.collectAsState()
    val readError by viewModel.faultCodeError.collectAsState()
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Diagnostic Scanner") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    // FIX: Removed Clear DTCs (Delete) button. This app is READ-ONLY.
                    // Mode 04 (Clear DTCs) is blocked by SafetyValidator at the transport layer.
                    // The clearDtcs() function in MainViewModel only clears local cache.
                    IconButton(onClick = { viewModel.clearDtcs() }) {
                        Icon(
                            Icons.Default.Info,
                            contentDescription = "Read-only mode info",
                            tint = CyberCyan
                        )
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
        Column(modifier = Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Button(
                onClick = { viewModel.readFaultCodes() },
                modifier = Modifier.fillMaxWidth(),
                enabled = !reading,
                colors = ButtonDefaults.buttonColors(containerColor = CyberCyan)
            ) {
                if (reading) {
                    CircularProgressIndicator(color = Color.Black, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(if (reading) "Reading..." else "Read fault codes")
            }
            readError?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(it, color = WarningRed, fontSize = 12.sp)
            }
            report?.let {
                Spacer(modifier = Modifier.height(12.dp))
                FaultCodeResult(it)
            }

            Spacer(modifier = Modifier.height(16.dp))

            // I/M readiness (owner gap analysis 2026-09-19): the monitors J1979 exposes, for
            // inspection / PUC prep. Read-only like everything else on this screen.
            val readiness by viewModel.readinessReport.collectAsState()
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = DarkSurface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "I/M Readiness (inspection / PUC)",
                        color = TextPrimaryDark,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { viewModel.fetchReadiness() },
                        colors = ButtonDefaults.buttonColors(containerColor = CyberCyan)
                    ) { Text("Check Monitors") }
                    Spacer(modifier = Modifier.height(8.dp))
                    when {
                        readiness == null -> Text(
                            "Not checked yet. Uses the same live link as the DTC scan: the ECU " +
                                "reports which of its emission self-tests ran and finished.",
                            color = TextSecondaryDark, fontSize = 12.sp
                        )
                        readiness!!.error != null -> Text(
                            readiness!!.error!!, color = WarningRed, fontSize = 12.sp
                        )
                        else -> {
                            readiness!!.cycle?.let { ReadinessBlock("This drive cycle (0141)", it) }
                            readiness!!.sinceCleared?.let { ReadinessBlock("Since codes cleared (0101)", it) }
                            if (readiness!!.cycle == null && readiness!!.sinceCleared == null) {
                                Text(
                                    "ECU returned frames but no monitor bits decoded.",
                                    color = WarningRed, fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            
            EngineTestCard(viewModel)
            Spacer(modifier = Modifier.height(24.dp))

            // Every reading stays stored; the list shows each code once with its first and last time.
            val saved = dtcs.groupBy { it.code to it.status }.values.map { rows -> rows.maxBy { it.timestamp } to rows.minOf { it.timestamp } }
            if (saved.isEmpty()) {
                Text("No saved fault codes.", color = TextSecondaryDark)
            } else {
                Text("Saved fault codes", color = TextPrimaryDark, fontWeight = FontWeight.Bold)
                saved.forEach { (dtc, firstMs) ->
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        colors = CardDefaults.cardColors(containerColor = DarkSurface)
                    ) {
                        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Warning, contentDescription = null, tint = WarningRed, modifier = Modifier.size(32.dp))
                            Spacer(modifier = Modifier.width(16.dp))
                            Column {
                                Text(dtc.code, style = MaterialTheme.typography.titleLarge, color = WarningRed, fontWeight = FontWeight.Bold)
                                Text(dtc.description, color = TextPrimaryDark)
                                Text("Status: ${dtc.status}", color = TextSecondaryDark, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "Last seen ${com.example.data.RecordTime.display(dtc.timestamp)}" +
                                        if (firstMs < dtc.timestamp) ", first seen ${com.example.data.RecordTime.display(firstMs)}" else "",
                                    color = TextSecondaryDark, style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The engine's own test results and the values it kept from the moment of a fault. */
@Composable
private fun EngineTestCard(viewModel: MainViewModel) {
    val report by viewModel.engineTests.collectAsState()
    val reading by viewModel.isReadingEngineTests.collectAsState()
    val error by viewModel.engineTestError.collectAsState()
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = DarkSurface)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Engine test results", color = TextPrimaryDark, fontWeight = FontWeight.Bold)
            Text("The engine tests itself while driving. Read the results while the car is standing.", color = TextSecondaryDark, fontSize = 12.sp)
            Button(
                onClick = { viewModel.readEngineTests() },
                enabled = !reading,
                colors = ButtonDefaults.buttonColors(containerColor = CyberCyan)
            ) { Text(if (reading) "Reading..." else "Read test results") }
            error?.let { Text(it, color = WarningRed, fontSize = 12.sp) }
            report?.let { r ->
                if (!r.answered) {
                    Text("No answer, so nothing is known. Is the ignition on?", color = ElectricAmber, fontSize = 12.sp)
                } else {
                    Text(
                        r.frozenCode?.let { "Values kept when $it occurred" } ?: "No values kept from a fault.",
                        color = if (r.frozenCode != null) WarningRed else TextSecondaryDark, fontSize = 12.sp
                    )
                    r.frozen.forEach { TestRow(it.label, it.text, TextPrimaryDark) }
                    if (r.tests.isEmpty()) Text("The engine reports no test results.", color = TextSecondaryDark, fontSize = 12.sp)
                    r.tests.forEach { t ->
                        TestRow(
                            "${t.name}, ${t.testName}",
                            when {
                                t.notRun -> "not run yet"
                                t.passed -> "passed"
                                else -> "outside limits"
                            } + if (t.notRun) "" else " (${t.value}, limits ${t.min} to ${t.max})",
                            when {
                                t.notRun -> TextSecondaryDark
                                t.passed -> Color(0xFF34C759)
                                else -> WarningRed
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TestRow(label: String, value: String, color: Color) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = TextPrimaryDark, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Spacer(modifier = Modifier.width(8.dp))
        Text(value, color = color, fontSize = 12.sp)
    }
}

/** What each control unit answered; "no codes" only where it really answered. */
@Composable
private fun FaultCodeResult(report: com.example.protocol.FaultCodeReader.Report) {
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = DarkSurface)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Checked ${com.example.data.RecordTime.display(report.atMs)}", color = TextPrimaryDark, fontWeight = FontWeight.Bold)
            report.readings.groupBy { it.module }.forEach { (module, readings) ->
                Text(module.name, color = CyberCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                if (readings.all { it.answer == com.example.protocol.FaultCodeReader.Answer.NO_ANSWER }) {
                    Text(
                        if (module.header == "7E0") "No answer, so nothing is known. Is the ignition on?" else "No answer.",
                        color = ElectricAmber, fontSize = 12.sp
                    )
                } else readings.forEach { r ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(r.kind.label, color = TextPrimaryDark, fontSize = 12.sp)
                        Text(
                            when (r.answer) {
                                com.example.protocol.FaultCodeReader.Answer.ANSWERED -> if (r.codes.isEmpty()) "No codes" else r.codes.joinToString(", ")
                                com.example.protocol.FaultCodeReader.Answer.REFUSED -> "Not supported"
                                com.example.protocol.FaultCodeReader.Answer.NO_ANSWER -> "No answer"
                            },
                            color = if (r.codes.isNotEmpty()) WarningRed else TextSecondaryDark, fontSize = 12.sp
                        )
                    }
                }
            }
        }
    }
}

/** One readiness window: verdict line plus every fitted monitor's completion state. */
@Composable
private fun ReadinessBlock(label: String, s: com.example.analysis.ReadinessMonitors.Status) {
    Spacer(modifier = Modifier.height(8.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = TextSecondaryDark, fontSize = 12.sp)
        Text(
            when {
                s.milOn -> "MIL ON + ${s.confirmedDtcCount} DTC"
                s.ready -> "READY"
                else -> "NOT READY"
            },
            color = when {
                s.milOn -> WarningRed
                s.ready -> Color(0xFF34C759)
                else -> ElectricAmber
            },
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp
        )
    }
    s.monitors.filter { it.supported }.forEach { m ->
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                m.name + if (m.continuous) " (continuous)" else "",
                color = TextPrimaryDark, fontSize = 12.sp
            )
            Text(
                if (m.complete) "complete" else "not complete",
                color = if (m.complete) TextSecondaryDark else WarningRed,
                fontSize = 12.sp
            )
        }
    }
    val unfitted = s.monitors.count { !it.supported }
    if (unfitted > 0) {
        Text(
            "$unfitted monitor(s) not fitted to this car - excluded from the verdict.",
            color = TextSecondaryDark, fontSize = 10.sp
        )
    }
}
