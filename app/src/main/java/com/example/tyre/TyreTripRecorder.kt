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
        var startedHere = false
        try {
            coroutineScope {
                launch {
                    if (!scanner.state.value.running) { startedHere = true; scanner.start() }
                    while (true) {
                        delay(RETRY_MS)
                        // For example location was off. Not when the owner pressed Stop: that leaves no problem text.
                        val s = scanner.state.value
                        if (!s.running && s.problem != null) { startedHere = true; scanner.start() }
                    }
                }
                scanner.state.collect { state ->
                    val due = state.sensors.values.filter { it.lastMs >= tripFrom && filter.isDue(it.reading, it.lastMs) }
                    if (due.isEmpty()) return@collect
                    val clock = System.currentTimeMillis() - SystemClock.elapsedRealtime()
                    val places = settings.tyrePositions.value
                    val lines = due.map {
                        TyreTripLog.toCsv(TyreTripLog.Row(clock + it.lastMs, it.reading.sensorId, places[it.reading.sensorId], it.reading.psi, it.reading.celsius))
                    }
                    withContext(Dispatchers.IO) { recordings.recordTyreRows(tripId, lines) }
                }
            }
        } finally {
            if (startedHere) scanner.stop() // a test the owner started before the trip goes on
        }
    }

    private companion object { const val RETRY_MS = 60_000L }
}
