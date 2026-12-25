package com.example.auto.media

import com.example.model.RealtimeEconomySnapshot
import com.example.model.TripEconomyStats
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure tile model for the Android Auto media screen.
 *
 * Adapted from Skoda-Kushaq-Connect (MIT, (c) 2026 Navyansh Kothari).
 * This object has NO android.* imports so JVM unit tests cover it.
 */
object CarTiles {

    /**
     * Visual severity level for a tile.
     */
    enum class Level {
        NORMAL,   // Within healthy range
        WARN,     // Approaching limit
        BAD,      // At or beyond limit
        UNKNOWN   // No live data available
    }

    /**
     * A single dashboard tile.
     *
     * @param id        Stable identifier (e.g. "speed", "rpm", "coolant")
     * @param label     Human-readable label shown on the tile
     * @param value     Formatted primary value ("--" when unknown)
     * @param unit      Unit suffix (km/h, rpm, °C, V, %, km, min)
     * @param caption   Secondary line or explanatory text
     * @param level     Visual severity
     * @param details   Additional {label, value} rows for the detail view
     */
    data class Tile(
        val id: String,
        val label: String,
        val value: String,
        val unit: String,
        val caption: String,
        val level: Level,
        val details: List<Pair<String, String>>
    ) {
        /**
         * Key that changes whenever anything visible on the tile changes.
         * Used by the UI to detect when a tile needs re-rendering.
         */
        fun key(): String = "$id|$label|$value|$unit|$caption|$level|${details.joinToString(";") { "${it.first}|${it.second}" }}"
    }

    /**
     * Input bundle for [build]. Pure data, no android.* types.
     *
     * @param connected       Whether the OBD adapter is currently connected
     * @param numeric         Live numeric PID map (plain PID key -> value), from LiveTelemetryStore.numericMap
     * @param economy         Real-time fuel economy snapshot
     * @param trip            Integrated trip economy stats
     * @param recording       Whether a trip recording is active
     */
    data class Input(
        val connected: Boolean,
        val numeric: Map<String, Double>,
        val economy: RealtimeEconomySnapshot,
        val trip: TripEconomyStats,
        val recording: Boolean
    )

    /**
     * Builds the nine tiles in the fixed order required by the Android Auto media screen:
     * speed (010D), mileage, distance, rpm (010C), coolant (0105),
     * battery (0142), fuel (012F, percent), trip time.
     */
    fun build(input: Input, thresholds: com.example.analysis.AlertRules.Thresholds = com.example.analysis.AlertRules.Thresholds()): List<Tile> {
        val connected = input.connected
        val numeric = input.numeric
        val economy = input.economy
        val trip = input.trip
        val recording = input.recording

        val tiles = mutableListOf<Tile>()

        // --- Speed (010D) ---
        tiles += buildSpeed(connected, numeric)

        // --- Mileage ---
        tiles += buildMileage(connected, economy, trip, recording)

        // --- Distance ---
        tiles += buildDistance(recording, trip)

        // --- RPM (010C) ---
        tiles += buildRpm(connected, numeric, thresholds)

        // --- Coolant (0105) ---
        tiles += buildCoolant(connected, numeric, thresholds)

        // --- Battery (0142) ---
        tiles += buildBattery(connected, numeric, thresholds)

        // --- Fuel (012F, percent) ---
        tiles += buildFuel(connected, numeric, thresholds)

        // --- Trip Time ---
        tiles += buildTripTime(recording, trip)

        return tiles
    }

    private fun buildSpeed(connected: Boolean, numeric: Map<String, Double>): Tile {
        val speed = if (connected) numeric["010D"] else null
        return when {
            speed == null -> Tile(
                id = "speed",
                label = "Speed",
                value = "--",
                unit = "km/h",
                caption = "Not available",
                level = Level.UNKNOWN,
                details = listOf("Now" to "--")
            )
            else -> {
                val speedInt = speed.roundToInt()
                Tile(
                    id = "speed",
                    label = "Speed",
                    value = String.format(Locale.US, "%d", speedInt),
                    unit = "km/h",
                    caption = String.format(Locale.US, "%d km/h", speedInt),
                    level = Level.NORMAL,
                    details = listOf("Now" to String.format(Locale.US, "%d km/h", speedInt))
                )
            }
        }
    }

    private fun buildMileage(connected: Boolean, economy: RealtimeEconomySnapshot, trip: TripEconomyStats, recording: Boolean): Tile {
        // Use display fields that already exist in RealtimeEconomySnapshot
        val isIdle = economy.isIdle
        val instantDisplay = economy.instantKmLDisplay
        val smoothedDisplay = economy.smoothedKmLDisplay
        val idleConsumption = economy.idleConsumptionLh

        return when {
            !connected -> Tile(
                id = "mileage",
                label = "Mileage",
                value = "--",
                unit = "",
                caption = "Not available",
                level = Level.UNKNOWN,
                details = listOf("Now" to "--", "Trip average" to "--", "Smoothed" to "--")
            )
            isIdle && idleConsumption != null -> {
                // At idle: show L/h
                val lh = String.format(Locale.US, "%.1f", idleConsumption)
                Tile(
                    id = "mileage",
                    label = "Mileage",
                    value = lh,
                    unit = "L/h",
                    caption = "$lh L/h (idle)",
                    level = Level.NORMAL,
                    details = listOf(
                        "Now" to "$lh L/h",
                        "Trip average" to (if (recording && trip.isFuelIntegrated && trip.averageKmL > 0) String.format(Locale.US, "%.1f km/L", trip.averageKmL) else "--"),
                        "Smoothed" to smoothedDisplay
                    )
                )
            }
            isIdle -> Tile(
                id = "mileage",
                label = "Mileage",
                value = "--",
                unit = "",
                caption = "Not available",
                level = Level.UNKNOWN,
                details = listOf("Now" to "--", "Trip average" to "--", "Smoothed" to "--")
            )
            instantDisplay == "—" -> Tile(
                id = "mileage",
                label = "Mileage",
                value = "--",
                unit = "",
                caption = "Not available",
                level = Level.UNKNOWN,
                details = listOf("Now" to "--", "Trip average" to "--", "Smoothed" to "--")
            )
            else -> {
                // instantKmLDisplay comes as "15.5 km/L"
                val value = instantDisplay.removeSuffix(" km/L")
                Tile(
                    id = "mileage",
                    label = "Mileage",
                    value = value,
                    unit = "km/L",
                    caption = instantDisplay,
                    level = Level.NORMAL,
                    details = listOf(
                        "Now" to instantDisplay,
                        "Trip average" to (if (recording && trip.isFuelIntegrated && trip.averageKmL > 0) String.format(Locale.US, "%.1f km/L", trip.averageKmL) else "--"),
                        "Smoothed" to smoothedDisplay
                    )
                )
            }
        }
    }

    private fun buildDistance(recording: Boolean, trip: TripEconomyStats): Tile {
        return if (recording) {
            val dist = String.format(Locale.US, "%.1f", trip.distanceKm)
            Tile(
                id = "distance",
                label = "Distance",
                value = dist,
                unit = "km",
                caption = "$dist km this trip",
                level = Level.NORMAL,
                details = listOf("This trip" to "$dist km", "Moving time" to formatDuration(trip.movingDurationSec))
            )
        } else {
            Tile(
                id = "distance",
                label = "Distance",
                value = "--",
                unit = "km",
                caption = "No trip running",
                level = Level.UNKNOWN,
                details = listOf("This trip" to "--", "Moving time" to "--")
            )
        }
    }

    private fun buildRpm(connected: Boolean, numeric: Map<String, Double>, thresholds: com.example.analysis.AlertRules.Thresholds): Tile {
        val rpm = if (connected) numeric["010C"] else null
        return when {
            rpm == null -> Tile(
                id = "rpm",
                label = "Engine",
                value = "--",
                unit = "rpm",
                caption = "Not available",
                level = Level.UNKNOWN,
                details = listOf("Now" to "-- rpm")
            )
            else -> {
                val rpmInt = rpm.roundToInt()
                Tile(
                    id = "rpm",
                    label = "Engine",
                    value = rpmInt.toString(),
                    unit = "rpm",
                    caption = String.format(Locale.US, "%d rpm", rpmInt),
                    level = if (rpm >= thresholds.rpm) Level.WARN else Level.NORMAL,
                    details = listOf("Now" to String.format(Locale.US, "%d rpm", rpmInt))
                )
            }
        }
    }

    private fun buildCoolant(connected: Boolean, numeric: Map<String, Double>, thresholds: com.example.analysis.AlertRules.Thresholds): Tile {
        val coolant = if (connected) numeric["0105"] else null
        return when {
            coolant == null -> Tile(
                id = "coolant",
                label = "Engine temp",
                value = "--",
                unit = "°C",
                caption = "Not available",
                level = Level.UNKNOWN,
                details = listOf("Now" to "-- °C", "State" to "—")
            )
            else -> {
                val c = coolant.roundToInt()
                val level = if (coolant >= thresholds.coolantC) Level.BAD else Level.NORMAL
                val state = com.example.analysis.LiveStatus.coolant(coolant, numeric["010C"], thresholds).text
                Tile(
                    id = "coolant",
                    label = "Engine temp",
                    value = c.toString(),
                    unit = "°C",
                    caption = String.format(Locale.US, "%d °C %s", c, state.lowercase()),
                    level = level,
                    details = listOf("Now" to String.format(Locale.US, "%d °C", c), "State" to state)
                )
            }
        }
    }

    private fun buildBattery(connected: Boolean, numeric: Map<String, Double>, thresholds: com.example.analysis.AlertRules.Thresholds): Tile {
        val volts = if (connected) numeric["0142"] else null
        val rpm = numeric["010C"]
        val isEngineRunning = rpm != null && rpm > 0
        return when {
            volts == null -> Tile(
                id = "battery",
                label = "Battery",
                value = "--",
                unit = "V",
                caption = "Not available",
                level = Level.UNKNOWN,
                details = listOf("Now" to "-- V", "State" to "—")
            )
            else -> {
                val v = String.format(Locale.US, "%.1f", volts)
                val level = if (isEngineRunning && (volts <= thresholds.voltageLowV || volts >= thresholds.voltageHighV)) Level.BAD else Level.NORMAL
                val state = when {
                    !isEngineRunning -> ""
                    volts <= thresholds.voltageLowV -> "Low, engine running"
                    volts >= thresholds.voltageHighV -> "High"
                    else -> ""
                }
                Tile(
                    id = "battery",
                    label = "Battery",
                    value = v,
                    unit = "V",
                    caption = "$v V $state".trim(),
                    level = level,
                    details = listOf("Now" to "$v V", "State" to (state.ifBlank { "—" }))
                )
            }
        }
    }

    private fun buildFuel(connected: Boolean, numeric: Map<String, Double>, thresholds: com.example.analysis.AlertRules.Thresholds): Tile {
        val fuelPct = if (connected) numeric["012F"] else null
        return when {
            fuelPct == null -> Tile(
                id = "fuel",
                label = "Fuel",
                value = "--",
                unit = "%",
                caption = "Not available",
                level = Level.UNKNOWN,
                details = listOf("Fuel left" to "-- %")
            )
            else -> {
                val pct = fuelPct.roundToInt().coerceIn(0, 100)
                val level = if (fuelPct <= thresholds.fuelPct) Level.WARN else Level.NORMAL
                Tile(
                    id = "fuel",
                    label = "Fuel",
                    value = pct.toString(),
                    unit = "%",
                    caption = "$pct% full",
                    level = level,
                    details = listOf("Fuel left" to "$pct%")
                )
            }
        }
    }


    private fun buildTripTime(recording: Boolean, trip: TripEconomyStats): Tile {
        return if (recording) {
            val totalSec = trip.tripDurationSec
            val (display, unit) = formatEngineTime(totalSec)
            Tile(
                id = "trip_time",
                label = "Trip time",
                value = display,
                unit = unit,
                caption = formatDuration(totalSec) + " running",
                level = Level.NORMAL,
                details = listOf(
                    "Trip duration" to formatDuration(totalSec),
                    "Idling" to formatDuration(trip.idleDurationSec),
                    "Moving" to formatDuration(trip.movingDurationSec)
                )
            )
        } else {
            Tile(
                id = "trip_time",
                label = "Trip time",
                value = "--",
                unit = "min",
                caption = "No trip running",
                level = Level.UNKNOWN,
                details = listOf("Trip duration" to "--", "Idling" to "--", "Moving" to "--")
            )
        }
    }

    /**
     * Formats seconds as "N min" or "H:MM h : min" for the engine time tile.
     * Mirrors CarTiles.engineTime from the reference.
     */
    private fun formatEngineTime(sec: Long): Pair<String, String> {
        val m = sec / 60
        return if (m < 60) {
            "$m" to "min"
        } else {
            String.format(Locale.US, "%d:%02d", m / 60, m % 60) to "h : min"
        }
    }

    private fun formatDuration(sec: Long): String {
        val m = sec / 60
        return if (m < 60) {
            "$m min"
        } else {
            "${m / 60} h ${m % 60} min"
        }
    }
}