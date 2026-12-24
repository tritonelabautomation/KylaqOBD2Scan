package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.analysis.MidClusterData
import com.example.analysis.ThreeWayFuelComparator
import com.example.analysis.TripFuelSummary
import com.example.data.CsvExporter
import com.example.data.RawLogManager
import com.example.data.RecordTime
import com.example.data.RecordingManager
import com.example.data.SessionRecoveryPolicy
import com.example.data.db.TripRepository
import com.example.model.Direction
import com.example.model.ResponseStatus
import com.example.model.TransactionRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** One trip in the app is one trip on the car's display: a stop of up to 120 minutes belongs to it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TripContinuesLikeCarDisplayTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val repo = TripRepository(context)
    private val rawLogs = File(context.filesDir, "raw_logs")
    private lateinit var manager: RecordingManager

    @Before fun setup() {
        File(context.filesDir, "recordings").deleteRecursively()
        rawLogs.deleteRecursively(); rawLogs.mkdirs()
        runBlocking { repo.deleteAllTrips() }
        manager = newManager()
    }

    private fun newManager() = RecordingManager(context, RawLogManager(rawLogs), repo)
    private fun saved(id: String) = File(manager.recordingsDir, "session_$id/${id}_transactions.csv")

    private fun drive(m: RecordingManager, rows: Int) = repeat(rows) { i ->
        val t = System.currentTimeMillis() + i
        m.recordTransaction(row(t, 1500.0))
    }

    private fun row(t: Long, rpm: Double, direction: Direction = Direction.RX, status: ResponseStatus = ResponseStatus.OK) = TransactionRecord(
        timestampUtc = RecordTime.stamp(t), timestampMonotonic = t, direction = direction, canRxId = "7E8", requestHex = "010C",
        responseHex = "410C0F28", service = "01", pid = "0C", rawPayload = "0F28", decodedParameter = "RPM", decodedValue = rpm,
        decodedValueDisplay = "$rpm", unit = "rpm", responseStatus = status
    )

    /** Moves the end of the saved trip into the past. */
    private fun engineOff(id: String, minutesAgo: Long) {
        val f = manager.journal.finishedFile(id)
        val t = System.currentTimeMillis() - minutesAgo * 60_000L
        f.writeText(f.readText().replace(Regex("lastEngineOnMillis=\\d+"), "lastEngineOnMillis=$t"))
    }

    @Test fun `a stop of 119 minutes stays in the trip and every row is kept once`() = runBlocking {
        val id = manager.startOrResumeRecording()!!.sessionId
        drive(manager, 40)
        assertEquals(40, manager.stopRecording(continuable = true)!!.transactionCount)
        assertEquals("saved right after the stop", 40, repo.sampleCountForTrip(id))
        engineOff(id, 119)

        assertEquals(id, manager.startOrResumeRecording()!!.sessionId)
        drive(manager, 25)
        assertEquals(65, manager.stopRecording(continuable = true)!!.transactionCount)
        assertEquals(65, CsvExporter.readTransactionsFromCsv(saved(id), mustBeComplete = true).size)
        assertEquals(65, repo.sampleCountForTrip(id))
        assertEquals(1, repo.getAllTrips().size)
        assertEquals(1, manager.savedRecordings.value.size)
    }

    @Test fun `after 121 minutes a new trip starts`() = runBlocking {
        val id = manager.startOrResumeRecording()!!.sessionId
        drive(manager, 10)
        manager.stopRecording(continuable = true)
        engineOff(id, 121)
        assertNotEquals(id, manager.startOrResumeRecording()!!.sessionId)
        drive(manager, 5)
        manager.stopRecording(continuable = true)
        assertEquals(10, repo.sampleCountForTrip(id))
        assertEquals(2, repo.getAllTrips().size)
    }

    @Test fun `a trip stopped by the user, deleted or merged does not go on`() = runBlocking {
        val stopped = manager.startOrResumeRecording()!!.sessionId
        drive(manager, 5)
        manager.stopRecording()
        val second = manager.startOrResumeRecording()!!.sessionId
        assertNotEquals(stopped, second)

        drive(manager, 5)
        manager.stopRecording(continuable = true)
        File(manager.recordingsDir, "session_$second").deleteRecursively()
        val third = manager.startOrResumeRecording()!!.sessionId
        assertNotEquals("deleted", second, third)

        drive(manager, 5)
        manager.stopRecording(continuable = true)
        assertNotNull(manager.mergeSessions(listOf(stopped, third)))
        assertNotEquals("merged", third, manager.startOrResumeRecording()!!.sessionId)
    }

    @Test fun `an older trip never goes on after a newer one`() = runBlocking {
        val older = manager.startOrResumeRecording()!!.sessionId
        drive(manager, 5)
        // The app is killed; the user then records a trip by hand and stops it.
        val m = newManager()
        val newer = m.startRecording()!!.sessionId
        drive(m, 5)
        m.stopRecording()
        m.journal.txFile(older).setLastModified(System.currentTimeMillis() - 60_000L)
        val next = m.startOrResumeRecording()!!.sessionId
        assertFalse(next == older || next == newer)
    }

    @Test fun `a kill in the second part loses nothing`() = runBlocking {
        val id = manager.startOrResumeRecording()!!.sessionId
        drive(manager, 30)
        manager.stopRecording(continuable = true)
        manager.startOrResumeRecording()
        drive(manager, 12)
        manager.journal.txFile(id).appendText("$id,2026-12-")   // half a row at the kill

        val again = newManager()
        assertEquals("goes on after a restart of the app", id, again.startOrResumeRecording()!!.sessionId)
        drive(again, 3)
        val last = newManager()                                  // killed again, never restarted in time
        last.recoverUnfinishedSessions(skipFreshMs = 0L)
        assertEquals(45, repo.sampleCountForTrip(id))
        assertEquals(45, CsvExporter.readTransactionsFromCsv(saved(id), mustBeComplete = true).size)
        assertEquals(1, repo.getAllTrips().size)
    }

    @Test fun `engine starts while the trip is being saved`() = runBlocking {
        val id = manager.startOrResumeRecording()!!.sessionId
        drive(manager, 200)
        val save = Thread { runBlocking { manager.stopRecording(continuable = true) } }.apply { start() }
        while (manager.isRecording.value) Thread.sleep(1)
        assertEquals(id, manager.startOrResumeRecording()!!.sessionId)
        drive(manager, 7)
        save.join()
        assertFalse("the trip runs, so it is not finished", manager.journal.finishedFile(id).exists())
        drive(manager, 3)
        manager.stopRecording(continuable = true)
        assertEquals(210, repo.sampleCountForTrip(id))
    }

    @Test fun `live totals restart only for a new trip and a new name is kept`() = runBlocking {
        val starts = mutableListOf<Boolean>()
        manager.onTripStart = { starts += it }
        val id = manager.startOrResumeRecording()!!.sessionId
        drive(manager, 5)
        manager.stopRecording(continuable = true)
        manager.renameRecording(id, "Office")
        assertEquals("Office", manager.startOrResumeRecording()!!.sessionName)
        drive(manager, 5)
        manager.stopRecording(continuable = true)
        assertEquals("Office", manager.savedRecordings.value.single().metadata.sessionName)
        assertEquals(listOf(false, true), starts)
    }

    @Test fun `trip age is measured with one clock`() {
        manager.startRecording()
        assertTrue(manager.currentSessionAgeMs()!! in 0..60_000)
    }

    @Test fun `driving time has no stops, and a photo of half the trip does not calibrate`() {
        // 20 min driving, 3 min engine off at a crossing, 10 min driving, 60 min parked, 30 min driving
        val rpm = mutableListOf<Pair<Long, Double>>()
        var t = 1_798_000_000_000L
        fun part(minutes: Int, value: Double) { repeat(minutes * 10) { rpm += t to value; t += 6000 } }
        part(20, 1500.0); part(3, 0.0); part(10, 1500.0); part(5, 0.0); t += 55 * 60_000L; part(30, 1500.0)
        val driving = TripFuelSummary.drivingSeconds(rpm)
        assertEquals(63 * 60.0, driving.toDouble(), 20.0)

        val s = TripFuelSummary.summarize(
            rpm.map { TripFuelSummary.SamplePoint("0C", it.first, it.second) } +
                rpm.map { TripFuelSummary.SamplePoint("0D", it.first, if (it.second > 0) 40.0 else 0.0) } +
                rpm.map { TripFuelSummary.SamplePoint("9D", it.first, if (it.second > 0) 0.6 else 0.0) }
        )
        assertEquals("average speed as on the display", s.distanceKm / 63 * 60, s.averageSpeedKmh, 0.5)
        fun mid(km: Double, min: Int) = MidClusterData("x", durationMinutes = min, durationText = "", distanceKm = km, avgFuelEconomyKmL = 14.0, avgSpeedKmh = 38.0)
        val whole = ThreeWayFuelComparator.compare("x", s, mid(s.distanceKm, 63))
        assertNotNull(whole.calibrationRatio)
        assertTrue(whole.durationDiscrepancyMin!! <= 1)
        val half = ThreeWayFuelComparator.compare("x", s, mid(s.distanceKm / 2, 33))
        assertNull(half.calibrationRatio)
        assertTrue(half.primaryInsightVerdict.contains("not used for calibration"))
        assertTrue(SessionRecoveryPolicy.isResumable(120 * 60_000L))
    }
}
