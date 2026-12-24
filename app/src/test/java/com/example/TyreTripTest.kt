package com.example

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.location.LocationManager
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupContents
import com.example.backup.BackupLayout
import com.example.data.*
import com.example.data.db.TripRepository
import com.example.model.Direction
import com.example.model.TransactionRecord
import com.example.tyre.*
import com.example.tyre.TyrePosition.*
import com.example.tyre.TyreSensorScanner.Use.SCREEN
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File
import java.time.Duration

/** Tyre data is saved per trip only when wanted, survives what a trip survives, and never touches the OBD files. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TyreTripTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val repo = TripRepository(context)
    private val rawLogs = File(context.filesDir, "raw_logs")
    private val settings = SettingsRepository(context)
    private val scanner = TyreSensorScanner(context) { it in settings.tyrePositions.value }
    private lateinit var manager: RecordingManager

    @Before fun setup() {
        File(context.filesDir, "recordings").deleteRecursively()
        rawLogs.deleteRecursively(); rawLogs.mkdirs()
        runBlocking { repo.deleteAllTrips() }
        context.getSharedPreferences("tyre_last_values", Context.MODE_PRIVATE).edit().clear().commit()
        settings.setSaveTyreData(false)
        settings.tyrePositions.value.keys.forEach { settings.setTyrePosition(it, null) }
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(adapter()).setEnabled(true)
        shadowOf(context.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        manager = newManager()
    }

    @After fun end() { TyreSensorScanner.Use.entries.forEach(scanner::stop); settings.setSaveTyreData(false) }

    private fun newManager() = RecordingManager(context, RawLogManager(rawLogs), repo)
    private fun adapter() = context.getSystemService(BluetoothManager::class.java).adapter
    private fun listeners(): Set<ScanCallback> = shadowOf(adapter().bluetoothLeScanner).scanCallbacks

    private fun scanMode() = shadowOf(adapter().bluetoothLeScanner).activeScans.single().scanSettings()!!.scanMode

    /** Lets main-thread work and the file writing on the IO threads finish. */
    private fun settle() = repeat(8) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(15) }

    private fun hear(id: String, psi: Int, celsius: Int) {
        val frame = TyreReading.PREFIX + id.chunked(2).map { it.toInt(16).toByte() } + psi.toByte() + (celsius + 110).toByte()
        val ad = byteArrayOf(26, 0xFF.toByte(), 0x4C, 0) + frame
        val record = ReflectionHelpers.callStaticMethod<ScanRecord>(ScanRecord::class.java, "parseFromBytes", ClassParameter.from(ByteArray::class.java, ad))
        val result = ScanResult(adapter().getRemoteDevice("00:11:22:33:44:55"), 0, 1, 0, 255, 127, -50, 0, record, 0L)
        listeners().forEach { it.onScanResult(1, result) }
        settle()
    }

    private fun pass(seconds: Long) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds)); settle() }

    private fun obd(n: Int) = repeat(n) { i ->
        val t = System.currentTimeMillis() + i
        manager.recordTransaction(TransactionRecord(
            timestampUtc = RecordTime.stamp(t), timestampMonotonic = t, direction = Direction.RX, canRxId = "7E8", requestHex = "010C",
            responseHex = "410C0F28", service = "01", pid = "0C", rawPayload = "0F28", decodedParameter = "RPM", decodedValue = 970.0,
            decodedValueDisplay = "970", unit = "rpm"
        ))
    }

    private fun tyreFile(id: String) = File(manager.recordingsDir, "session_$id/${id}_tyres.csv")

    @Test fun `off means no listening and no file`() = runBlocking {
        TyreTripRecorder(scanner, manager, settings).watch()
        val id = manager.startRecording()!!.sessionId
        settle(); obd(3)
        assertFalse(scanner.state.value.running)
        assertEquals(0, listeners().size)
        val saved = manager.stopRecording()!!
        assertFalse(tyreFile(id).exists())
        assertFalse(java.util.zip.ZipFile(saved.zipFile!!).use { z -> z.entries().asSequence().any { "tyres" in it.name } })
    }

    @Test fun `on saves changes and one per minute, in the folder and bundle, and stops with the trip`() = runBlocking {
        settings.setSaveTyreData(true)
        settings.setTyrePosition("52c44f", FRONT_RIGHT)
        TyreTripRecorder(scanner, manager, settings).watch()
        settle()
        assertFalse("nothing without a trip", scanner.state.value.running)
        val id = manager.startRecording()!!.sessionId
        settle()
        assertTrue(scanner.state.value.running)
        obd(3)
        hear("52c44f", 31, 22); pass(5)
        hear("52c44f", 31, 22); pass(5)
        hear("52c44f", 32, 22); pass(5)
        settings.setTyrePosition("0a8172", REAR_RIGHT)
        hear("0a8172", 32, 21); pass(61)
        hear("52c44f", 32, 22)
        obd(3)
        val saved = manager.stopRecording()!!
        settle()
        assertFalse(scanner.state.value.running)
        val rows = TyreTripLog.read(tyreFile(id))
        assertEquals(listOf("52c44f" to 31, "52c44f" to 32, "0a8172" to 32, "52c44f" to 32), rows.map { it.sensorId to it.psi })
        assertEquals(listOf(FRONT_RIGHT, FRONT_RIGHT, REAR_RIGHT, FRONT_RIGHT), rows.map { it.position })
        assertEquals(6, saved.transactionCount)
        assertTrue(java.util.zip.ZipFile(saved.zipFile!!).use { it.getEntry("${id}_tyres.csv") != null })
        assertTrue(BackupContents.pick(manager.recordingsDir, rawLogs).any { it.name == "${id}_tyres.csv" })
        assertEquals("OBD file has the same columns as ever", CsvExporter.TRANSACTIONS_HEADER, saved.transactionCsvFile!!.useLines { it.first { l -> !l.startsWith("#") } })
    }

    @Test fun `the open screen and a trip share the listening`() = runBlocking {
        settings.setSaveTyreData(true)
        settings.setTyrePosition("52c44f", FRONT_RIGHT)
        scanner.start(SCREEN); settle(); hear("52c44f", 30, 20); pass(5)
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, scanMode())
        TyreTripRecorder(scanner, manager, settings).watch()
        val id = manager.startRecording()!!.sessionId
        settle(); obd(2)
        assertEquals("least radio time during a trip", ScanSettings.SCAN_MODE_LOW_POWER, scanMode())
        hear("52c44f", 31, 22); pass(5)
        scanner.stop(SCREEN); settle()
        assertTrue("closing the screen does not stop the trip's listening", scanner.state.value.running)
        hear("52c44f", 32, 22)
        hear("abcdef", 40, 30)
        scanner.start(SCREEN)
        manager.stopRecording(); settle()
        assertTrue("the open screen goes on", scanner.state.value.running)
        assertEquals(1, listeners().size)
        scanner.stop(SCREEN)
        assertEquals(0, listeners().size)
        assertEquals("only in the trip, and no foreign sensor", listOf(31, 32), TyreTripLog.read(tyreFile(id)).map { it.psi })
    }

    @Test fun `last values of placed sensors are there after a restart`() {
        settings.setTyrePosition("52c44f", FRONT_RIGHT)
        scanner.start(SCREEN); settle()
        hear("52c44f", 31, 22); hear("abcdef", 40, 30)
        assertEquals(setOf("52c44f", "abcdef"), scanner.state.value.sensors.keys)
        val before = scanner.state.value.sensors.getValue("52c44f")
        val again = TyreSensorScanner(context) { true }.state.value
        assertFalse(again.running)
        assertEquals(mapOf("52c44f" to before.copy(upMs = null)), again.sensors)
        assertEquals(emptyMap<String, Any>(), TyreSensorScanner.decodeLast("x;1,2,3;a,b,c,d"))
        assertEquals(listOf("5 s ago", "2 min ago", "3 h ago", "2 days ago"), listOf(5L, 150, 3 * 3600, 49 * 3600).map { com.example.ui.screens.ageText(it * 1000) })
    }

    @Test fun `listening starts later when location was off`() = runBlocking {
        settings.setSaveTyreData(true)
        val location = shadowOf(context.getSystemService(LocationManager::class.java))
        location.setLocationEnabled(false)
        TyreTripRecorder(scanner, manager, settings).watch()
        manager.startRecording(); settle()
        assertFalse(scanner.state.value.running)
        location.setLocationEnabled(true); pass(61)
        assertTrue(scanner.state.value.running)
        obd(1); manager.stopRecording(); settle()
        assertFalse(scanner.state.value.running)
    }

    @Test fun `a killed trip keeps its tyre data, resumed or recovered`() = runBlocking {
        val id = manager.startRecording()!!.sessionId
        obd(3)
        manager.recordTyreRows(id, listOf(TyreTripLog.toCsv(TyreTripLog.Row(1_791_000_000_000, "52c44f", FRONT_RIGHT, 31, 22))))
        manager.recordTyreRows("another1", listOf("x"))
        manager = newManager()
        assertEquals(id, manager.resumeRecording(id)!!.sessionId)
        manager.recordTyreRows(id, listOf(TyreTripLog.toCsv(TyreTripLog.Row(1_791_000_060_000, "52c44f", FRONT_RIGHT, 33, null))))
        obd(2)
        manager = newManager()
        manager.recoverUnfinishedSessions()
        assertEquals(listOf(31, 33), TyreTripLog.read(tyreFile(id)).map { it.psi })
        assertFalse(manager.journal.tyreFile(id).exists())
        assertFalse(manager.journal.tyreFile("another1").exists())
    }

    @Test fun `merge and restore bring the tyre data along`() = runBlocking {
        val ids = (0..1).map { n ->
            val id = manager.startRecording()!!.sessionId
            obd(3)
            manager.recordTyreRows(id, listOf(TyreTripLog.toCsv(TyreTripLog.Row(1_791_000_000_000 + n * 60_000, "52c44f", FRONT_RIGHT, 31 + n, 22))))
            manager.stopRecording(); id
        }
        val merged = manager.mergeSessions(ids.reversed())!!.metadata.sessionId
        assertEquals(listOf(31, 32), TyreTripLog.read(tyreFile(merged)).map { it.psi })

        val before = tyreFile(ids[0]).readText()
        val zip = File(context.cacheDir, "all.zip")
        ZipExporter.createTripZip(zip, BackupContents.pick(manager.recordingsDir, rawLogs))
        manager.recordingsDir.listFiles()!!.forEach { it.deleteRecursively() }
        repo.deleteAllTrips()
        val r = ZipImporter.importTripZip(context, Uri.fromFile(zip), manager.recordingsDir, repo)
        assertTrue(r.message, r.success)
        assertEquals(before, tyreFile(ids[0]).readText())
        assertTrue(tyreFile(ids[1]).exists() && tyreFile(merged).exists())
    }

    @Test fun `places, summary and file names`() {
        var p = emptyMap<String, TyrePosition>()
        p = TyrePositions.assign(p, "a", FRONT_LEFT); p = TyrePositions.assign(p, "b", REAR_LEFT); p = TyrePositions.assign(p, "a", REAR_LEFT)
        assertEquals(mapOf("a" to REAR_LEFT), p)
        assertEquals(p, TyrePositions.decode(TyrePositions.encode(p)))
        assertEquals(emptyMap<String, TyrePosition>(), TyrePositions.decode("x;=FL;b=??"))
        assertEquals(emptyMap<String, TyrePosition>(), TyrePositions.assign(p, "a", null))
        settings.setTyrePosition("56bae1", SPARE)
        assertEquals(SPARE, SettingsRepository(context).tyrePositions.value["56bae1"])

        val t = 1_791_000_000_000
        fun row(min: Int, id: String, pos: TyrePosition?, psi: Int, c: Int?) = TyreTripLog.Row(t + min * 60_000, id, pos, psi, c)
        val rows = listOf(row(9, "b", FRONT_LEFT, 35, 40), row(0, "b", FRONT_LEFT, 32, null), row(1, "b", FRONT_LEFT, 32, 22), row(2, "a", null, 28, null))
        assertEquals(rows, rows.map { TyreTripLog.parse(TyreTripLog.toCsv(it)) })
        assertNull("cut off by a kill", TyreTripLog.parse(TyreTripLog.toCsv(rows[0]).dropLast(4)))
        val s = TyreTripLog.summarise(rows, mapOf("a" to SPARE, "b" to REAR_RIGHT))
        assertEquals("the place during the trip counts", listOf(FRONT_LEFT, SPARE), s.map { it.position })
        assertEquals(listOf(32, 35, 22, 40), s[0].run { listOf(first.psi, last.psi, startCelsius, endCelsius) })
        assertNull(s[1].startCelsius)
        assertEquals(BackupLayout.Kind.TYRES, BackupLayout.kindOf("2df90142_tyres.csv"))
        assertEquals("my_trip_1", BackupLayout.sessionIdOf("my_trip_1_tyres.csv"))
    }
}
