package com.example.tyre

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Listens for tyre sensors while the Tyres screen is open, or during a trip when [TyreTripRecorder] saves them.
 * It only listens: nothing is paired or sent, other apps still hear the sensors.
 *
 * @param hasPlace true for the owner's own sensors. Only their last values are kept when the app is closed.
 */
class TyreSensorScanner(private val context: Context, private val hasPlace: (String) -> Boolean) {
    enum class Use { TRIP, SCREEN }

    /** @param upMs time since boot, null when the value is from before this app start. */
    data class Sensor(val reading: TyreReading, val heardAtMs: Long, val upMs: Long?)
    data class State(val running: Boolean = false, val sensors: Map<String, Sensor> = emptyMap(), val problem: String? = null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs = context.getSharedPreferences("tyre_last_values", Context.MODE_PRIVATE)
    private val uses = mutableSetOf<Use>()
    private var job: Job? = null
    private var mode = 0
    private val _state = MutableStateFlow(State(sensors = decodeLast(prefs.getString("values", null))))
    val state: StateFlow<State> = _state.asStateFlow()

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val r = TyreReading.decode(result.scanRecord?.getManufacturerSpecificData(TyreReading.COMPANY_ID)) ?: return
            val heard = Sensor(r, System.currentTimeMillis(), SystemClock.elapsedRealtime())
            _state.update { it.copy(sensors = it.sensors + (r.sensorId to heard)) }
            if (hasPlace(r.sensorId)) prefs.edit().putString("values", encodeLast(_state.value.sensors.filterKeys(hasPlace))).apply()
        }

        override fun onScanFailed(errorCode: Int) {
            halt()
            _state.update { it.copy(problem = "Android could not listen (error $errorCode). Switch Bluetooth off and on.") }
        }
    }

    /** Also tries again after a problem. */
    fun start(use: Use) {
        uses += use
        listenAsNeeded()
    }

    fun stop(use: Use) {
        if (!uses.remove(use)) return
        if (uses.isEmpty()) halt() else listenAsNeeded()
    }

    private fun listenAsNeeded() {
        // The OBD adapter shares the radio, so a trip gets the mode with the least radio time.
        val wanted = if (Use.TRIP in uses) ScanSettings.SCAN_MODE_LOW_POWER else ScanSettings.SCAN_MODE_LOW_LATENCY
        if (job != null && wanted == mode) return
        halt()
        mode = wanted
        val problem = missing()
        _state.update { it.copy(running = problem == null, problem = problem) }
        if (problem != null) return
        job = scope.launch {
            // Android quietly slows down a scan that runs for long, so it is started afresh now and then.
            while (true) {
                if (!listen()) break
                delay(RESTART_MS)
                stopListening()
            }
        }
    }

    private fun halt() {
        job?.cancel()
        job = null
        stopListening()
        _state.update { it.copy(running = false) }
    }

    private fun adapter() = context.getSystemService(BluetoothManager::class.java)?.adapter

    @SuppressLint("MissingPermission")
    private fun listen(): Boolean = try {
        val scanner: BluetoothLeScanner = checkNotNull(adapter()?.bluetoothLeScanner) { "Bluetooth is off" }
        val filter = ScanFilter.Builder().setManufacturerData(TyreReading.COMPANY_ID, TyreReading.PREFIX).build()
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(mode).build(), callback)
        true
    } catch (e: Exception) { // SecurityException, or Bluetooth switched off in between
        job = null
        _state.update { it.copy(running = false, problem = "Could not listen: ${e.message}") }
        false
    }

    @SuppressLint("MissingPermission")
    private fun stopListening() {
        runCatching { adapter()?.bluetoothLeScanner?.stopScan(callback) }
    }

    private fun missing(): String? {
        fun denied(p: String) = ContextCompat.checkSelfPermission(context, p) != PackageManager.PERMISSION_GRANTED
        val location = context.getSystemService(LocationManager::class.java)
        return when {
            Build.VERSION.SDK_INT >= 31 && denied(Manifest.permission.BLUETOOTH_SCAN) -> "Allow \"Nearby devices\" for this app in Android settings."
            denied(Manifest.permission.ACCESS_FINE_LOCATION) -> "Allow precise location for this app in Android settings. Android needs it for this kind of sensor."
            adapter()?.isEnabled != true -> "Switch Bluetooth on."
            location == null || !LocationManagerCompat.isLocationEnabled(location) -> "Switch location (GPS) on. Android needs it for this kind of sensor."
            else -> null
        }
    }

    companion object {
        private const val RESTART_MS = 20 * 60_000L

        fun encodeLast(sensors: Map<String, Sensor>): String =
            sensors.values.joinToString(";") { "${it.reading.sensorId},${it.reading.psi},${it.reading.celsius ?: ""},${it.heardAtMs}" }

        fun decodeLast(text: String?): Map<String, Sensor> = text.orEmpty().split(';').mapNotNull { part ->
            val c = part.split(',').takeIf { it.size == 4 } ?: return@mapNotNull null
            val reading = TyreReading(c[0], c[1].toIntOrNull() ?: return@mapNotNull null, c[2].toIntOrNull())
            c[0] to Sensor(reading, c[3].toLongOrNull() ?: return@mapNotNull null, upMs = null)
        }.toMap()
    }
}
