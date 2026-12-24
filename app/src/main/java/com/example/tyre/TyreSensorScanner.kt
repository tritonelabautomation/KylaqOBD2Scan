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
 * Listens for tyre sensors: while the owner tests it, or during a trip when [TyreTripRecorder] saves them.
 *
 * The OBD adapter shares the phone's Bluetooth radio, so this uses the mode with the least radio time and
 * is off unless the owner switched one of these on. It only listens: nothing is paired or sent, other apps still hear the sensors.
 */
class TyreSensorScanner(private val context: Context) {
    data class Sensor(val reading: TyreReading, val rssi: Int, val count: Int, val firstMs: Long, val lastMs: Long)
    data class State(val running: Boolean = false, val sensors: Map<String, Sensor> = emptyMap(), val problem: String? = null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val r = TyreReading.decode(result.scanRecord?.getManufacturerSpecificData(TyreReading.COMPANY_ID)) ?: return
            val now = SystemClock.elapsedRealtime()
            _state.update { s ->
                val old = s.sensors[r.sensorId]
                s.copy(sensors = s.sensors + (r.sensorId to Sensor(r, result.rssi, (old?.count ?: 0) + 1, old?.firstMs ?: now, now)))
            }
        }

        override fun onScanFailed(errorCode: Int) {
            stop()
            _state.update { it.copy(problem = "Android could not listen (error $errorCode). Switch Bluetooth off and on.") }
        }
    }

    fun start() {
        if (job != null) return
        val problem = missing()
        _state.value = State(running = problem == null, problem = problem)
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

    fun stop() {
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
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), callback)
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

    private companion object { const val RESTART_MS = 20 * 60_000L }
}
