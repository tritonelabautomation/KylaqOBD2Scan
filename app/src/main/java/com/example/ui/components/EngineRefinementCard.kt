package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.analysis.EngineRefinementAnalyzer
import com.example.ui.theme.*
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EngineRefinementCard(
    comparison: EngineRefinementAnalyzer.ComparisonResult,
    driverRating: Int?,
    driverTags: List<String>,
    driverNote: String?,
    onUpdateDriverFeedback: (rating: Int?, tags: List<String>, note: String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val cur = comparison.current
    val scoreColor = when {
        cur.ecuRefinementScore >= 84 -> NeonEmerald
        cur.ecuRefinementScore >= 72 -> CyberCyan
        else -> ElectricAmber
    }
    var showNoteInput by remember(cur.tripId) { mutableStateOf(!driverNote.isNullOrBlank()) }
    var noteDraft by remember(cur.tripId, driverNote) { mutableStateOf(driverNote ?: "") }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, scoreColor.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header + ECU Refinement Score Badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Insights,
                        contentDescription = null,
                        tint = scoreColor,
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = "ENGINE REFINEMENT & CABIN NVH",
                            color = scoreColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = comparison.headlineVerdict,
                            color = TextPrimaryDark,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            lineHeight = 17.sp
                        )
                    }
                }
                Surface(
                    color = scoreColor.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, scoreColor.copy(alpha = 0.4f))
                ) {
                    Text(
                        text = "${cur.ecuRefinementScore}/100",
                        color = scoreColor,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // Interactive Driver Feel & Cabin Sound Rating Box
            Surface(
                color = DarkSurfaceElevated,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(
                    1.dp,
                    if (driverRating == null) ElectricAmber.copy(alpha = 0.45f) else NeonEmerald.copy(alpha = 0.35f)
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (driverRating == null) {
                                    "Rate how the engine felt & sounded on this trip:"
                                } else {
                                    "Your Engine Smoothness & Cabin Sound Rating:"
                                },
                                color = TextPrimaryDark,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = when (driverRating) {
                                    5 -> "5★ · Silky smooth, noticeably quieter cabin"
                                    4 -> "4★ · Refined & smooth feel"
                                    3 -> "3★ · Normal 3-cylinder feel"
                                    2 -> "2★ · Slightly coarse / audible drone"
                                    1 -> "1★ · Rough vibration or loud engine noise"
                                    else -> "Tap stars + tags so we compare your feel across trips & fuel batches"
                                },
                                color = if (driverRating != null && driverRating >= 4) NeonEmerald else TextSecondaryDark,
                                fontSize = 10.sp
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            for (star in 1..5) {
                                val selected = (driverRating ?: 0) >= star
                                Icon(
                                    imageVector = if (selected) Icons.Default.Star else Icons.Default.StarBorder,
                                    contentDescription = "Rate $star stars",
                                    tint = if (selected) ElectricAmber else TextSecondaryDark,
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clickable {
                                            val next = if (driverRating == star) null else star
                                            onUpdateDriverFeedback(next, driverTags, driverNote)
                                        }
                                        .padding(2.dp)
                                )
                            }
                        }
                    }

                    // Quick 1-Tap Feel Chips
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        EngineRefinementAnalyzer.ALL_FEEL_TAGS.forEach { tag ->
                            val active = tag in driverTags
                            val isPositive = tag in EngineRefinementAnalyzer.POSITIVE_FEEL_TAGS
                            val chipColor = if (isPositive) NeonEmerald else WarningRed
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (active) chipColor.copy(alpha = 0.2f) else Color.Transparent,
                                border = BorderStroke(
                                    1.dp,
                                    if (active) chipColor else TextSecondaryDark.copy(alpha = 0.35f)
                                ),
                                modifier = Modifier.clickable {
                                    val updated = if (active) driverTags - tag else driverTags + tag
                                    val autoRating = if (driverRating == null && !active) {
                                        if (isPositive) 5 else 2
                                    } else driverRating
                                    onUpdateDriverFeedback(autoRating, updated, driverNote)
                                }
                            ) {
                                Text(
                                    text = if (active) "✓ $tag" else tag,
                                    color = if (active) chipColor else TextSecondaryDark,
                                    fontSize = 10.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    // Optional Note Toggle / Editor
                    if (!showNoteInput) {
                        Text(
                            text = "+ Add short cabin sound / engine feel note",
                            color = CyberCyan,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clickable { showNoteInput = true }
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = noteDraft,
                                onValueChange = { noteDraft = it },
                                label = { Text("Cabin sound / smoothness note", fontSize = 10.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    onUpdateDriverFeedback(
                                        driverRating,
                                        driverTags,
                                        noteDraft.trim().takeIf { it.isNotBlank() }
                                    )
                                }
                            ) {
                                Text("Save", color = NeonEmerald, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                            }
                        }
                    }

                    comparison.driverCorrelationNote?.let { corr ->
                        Text(
                            text = corr,
                            color = NeonEmerald,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp
                        )
                    }
                }
            }

            // Objective ECU Refinement Metrics Grid (Real Telemetry vs Real Previous Trips)
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        RefinementMetricCell(
                            label = "3-Cyl Lugging (<1.46k)",
                            value = cur.lowRpmLuggingPct?.let { String.format(Locale.US, "%.1f%%", it) } ?: "—",
                            delta = comparison.deltaLuggingPct?.let {
                                String.format(Locale.US, "%s%.1f%% vs prev", if (it > 0) "+" else "", it)
                            },
                            deltaGood = (comparison.deltaLuggingPct ?: 0.0) <= 0.0,
                            modifier = Modifier.weight(1f)
                        )
                        RefinementMetricCell(
                            label = "Warm Idle Jitter (σ)",
                            value = cur.idleRpmJitter?.let { String.format(Locale.US, "±%.1f RPM", it) } ?: "—",
                            delta = comparison.deltaIdleJitter?.let {
                                String.format(Locale.US, "%s%.1f RPM vs prev", if (it > 0) "+" else "", it)
                            },
                            deltaGood = (comparison.deltaIdleJitter ?: 0.0) <= 0.0,
                            modifier = Modifier.weight(1f),
                            alignEnd = true
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.12f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        RefinementMetricCell(
                            label = "Mean Cylinder Torque",
                            value = cur.meanTorqueNm?.let { String.format(Locale.US, "%.0f Nm", it) } ?: "—",
                            delta = comparison.deltaMeanTorqueNm?.let {
                                String.format(Locale.US, "%s%.0f Nm vs prev", if (it > 0) "+" else "", it)
                            },
                            deltaGood = (comparison.deltaMeanTorqueNm ?: 0.0) <= 0.0,
                            modifier = Modifier.weight(1f)
                        )
                        RefinementMetricCell(
                            label = "Turbo Boost Active",
                            value = cur.boostActivePct?.let { String.format(Locale.US, "%.1f%%", it) } ?: "—",
                            delta = comparison.deltaBoostPct?.let {
                                String.format(Locale.US, "%s%.1f%% vs prev", if (it > 0) "+" else "", it)
                            },
                            deltaGood = (comparison.deltaBoostPct ?: 0.0) <= 0.0,
                            modifier = Modifier.weight(1f),
                            alignEnd = true
                        )
                    }
                }
            }

            // Bullet Telemetry Explanations
            if (comparison.bulletInsights.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    comparison.bulletInsights.forEach { bullet ->
                        Text(
                            text = "• $bullet",
                            color = TextSecondaryDark,
                            fontSize = 10.5.sp,
                            lineHeight = 14.5.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RefinementMetricCell(
    label: String,
    value: String,
    delta: String?,
    deltaGood: Boolean,
    modifier: Modifier = Modifier,
    alignEnd: Boolean = false
) {
    Column(
        modifier = modifier,
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start
    ) {
        Text(label, color = TextSecondaryDark, fontSize = 10.sp)
        Text(
            text = value,
            color = TextPrimaryDark,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace
        )
        if (delta != null) {
            Text(
                text = delta,
                color = if (deltaGood) NeonEmerald else ElectricAmber,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}
