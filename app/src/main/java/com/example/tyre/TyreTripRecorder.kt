package com.example.tyre

import android.os.SystemClock
import com.example.data.RecordingManager
import com.example.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saves tyre readings into the running trip while "Save tyre data during trips" is on (off by default).
 *
 * It only watches the recording. Nothing in the OBD path waits for it, and a failure here costs tyre
 * readings, never OBD readings.
 */
class TyreTripRecorder(
    private val scanner: TyreSensorScanner,
    private val recordings: RecordingManager,
    private val settings: SettingsRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun watch() {
        scope.launch {
            combine(recordings.isRecording, recordings.currentSessionMetadata, settings.saveTyreData) { recording, trip, wanted ->
                trip?.sessionId.takeIf { recording && wanted }
            }.distinctUntilChanged().collectLatest { tripId -> if (tripId != null) record(tripId) }
        }
    }

    private suspend fun record(tripId: String) {
        val tripFrom = SystemClock.elapsedRealtime()
        val filter = TyreRowFilter()
        try {
            coroutineScope {
                launch {
                    while (true) { // for example location was off when the trip began
                        delay(RETRY_MS)
                        if (!scanner.state.value.running) scanner.start(TyreSensorScanner.Use.TRIP)
                    }
                }
                scanner.start(TyreSensorScanner.Use.TRIP)
                scanner.state.collect { state ->
                    val places = settings.tyrePositions.value
                    // Without a place it may be the sensor of another car in traffic.
                    val due = state.sensors.values.filter { s ->
                        val up = s.upMs
                        up != null && up >= tripFrom && s.reading.sensorId in places && filter.isDue(s.reading, up)
                    }
                    if (due.isEmpty()) return@collect
                    val lines = due.map {
                        TyreTripLog.toCsv(TyreTripLog.Row(it.heardAtMs, it.reading.sensorId, places[it.reading.sensorId], it.reading.psi, it.reading.celsius))
                    }
                    withContext(Dispatchers.IO) { recordings.recordTyreRows(tripId, lines) }
                }
            }
        } finally {
            scanner.stop(TyreSensorScanner.Use.TRIP)
        }
    }

    private companion object { const val RETRY_MS = 60_000L }
}
