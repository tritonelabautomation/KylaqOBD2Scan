package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.CsvExporter
import com.example.data.MergedReadings
import com.example.data.RawLogManager
import com.example.data.RecordTime
import com.example.data.RecordingManager
import com.example.data.db.AppDatabase
import com.example.data.db.TripRepository
import com.example.model.Direction
import com.example.model.RecordingMetadata
import com.example.model.SynchronizedSample
import com.example.model.TransactionRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Merging must never lose, double or hide a reading. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MergeTripsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val repo = TripRepository(context)
    private lateinit var manager: RecordingManager
    private val t0 = 1_791_000_000_000L

    @Before fun setup() {
        File(context.filesDir, "recordings").deleteRecursively()
        manager = RecordingManager(context, RawLogManager(File(context.filesDir, "raw_logs").apply { mkdirs() }), repo)
        runBlocking { repo.deleteAllTrips() }
    }

    private fun rx(second: Int, shift: Int = 0, rpm: Int = second) = TransactionRecord(
        timestampUtc = RecordTime.stamp(t0 + second * 1000L + shift), timestampMonotonic = t0 + second * 1000L + shift,
        direction = Direction.RX, canRxId = "7E8", requestHex = "010C", responseHex = "410C%04X".format(rpm), service = "01",
        pid = "0C", rawPayload = "00", decodedParameter = "RPM", decodedValue = rpm / 4.0, decodedValueDisplay = "x", unit = "rpm"
    )
    private fun tx(second: Int) = rx(second, -100).copy(direction = Direction.TX, canTxId = "7E0", canRxId = "", responseHex = "", decodedValue = null, decodedValueDisplay = "")
    private fun live(seconds: IntRange) = seconds.flatMap { listOf(tx(it), rx(it)) }

    private suspend fun save(id: String, rows: List<TransactionRecord>) = manager.finalizeSession(
        RecordingMetadata(sessionId = id, sessionName = id, startTimeUtc = rows.first().timestampUtc), rows,
        listOf(SynchronizedSample(timestampUtc = rows.first().timestampUtc, timestampMonotonic = rows.first().timestampMonotonic)), null, false
    )

    private fun db() = AppDatabase.getInstance(context).openHelper.writableDatabase

    @Test fun `a reading in two trips is kept once, repeats inside one trip stay`() {
        val a = live(1..10)
        val rebuilt = (1..4).map { rx(it, 14) }
        val r = MergedReadings.combine(listOf(a, rebuilt))
        assertEquals(a, r.rows)
        assertEquals(4, r.repeated)
        assertEquals(a.size, MergedReadings.combine(listOf(a, a)).rows.size)
        assertEquals("far apart or other value", 3, MergedReadings.combine(listOf(listOf(rx(1)), listOf(rx(1, 51), rx(1, 5, rpm = 9)))).rows.size)
        assertEquals("inside one trip", 2, MergedReadings.combine(listOf(listOf(rx(1), rx(1, 5)), emptyList())).rows.size)
    }

    @Test fun `merged trip is complete in files and database and hides the originals`() = runBlocking {
        save("aaaa1111", live(1..40))
        save("bbbb2222", (1..10).map { rx(it, 14) } + live(50..60))
        val m = manager.mergeSessions(listOf("aaaa1111", "bbbb2222"))!!
        assertEquals(102, m.transactionCount)
        assertEquals(emptyList<String>(), manager.missingParts(m.metadata.sessionId, 102))
        assertEquals(m.metadata.sessionId, repo.getTripById("aaaa1111")!!.mergedIntoId)
        assertEquals(80, repo.sampleCountForTrip("aaaa1111"))
    }

    @Test fun `a merge that is not saved completely changes nothing and leaves nothing behind`() = runBlocking {
        save("aaaa1111", live(1..40))
        save("bbbb2222", live(50..60))
        db().execSQL("CREATE TRIGGER full BEFORE INSERT ON telemetry_samples WHEN NEW.sequence = 90 BEGIN SELECT RAISE(ABORT, 'disk full'); END")
        try {
            val e = runCatching { manager.mergeSessions(listOf("aaaa1111", "bbbb2222")) }.exceptionOrNull()
            assertTrue("$e", e!!.message!!.contains("database"))
        } finally { db().execSQL("DROP TRIGGER full") }
        assertEquals(setOf("aaaa1111", "bbbb2222"), repo.recentTrips(10).map { it.id }.toSet())
        assertNull(repo.getTripById("aaaa1111")!!.mergedIntoId)
        assertEquals(setOf("session_aaaa1111", "session_bbbb2222"), manager.recordingsDir.list()!!.toSet())
    }

    @Test fun `every damaged part of a trip is noticed`() = runBlocking {
        save("aaaa1111", live(1..5))
        val dir = File(manager.recordingsDir, "session_aaaa1111")
        assertEquals(emptyList<String>(), manager.missingParts("aaaa1111", 10))
        File(dir, "aaaa1111_transactions.csv").let { it.writeText(it.readLines().dropLast(1).joinToString("\n")) }
        File(dir, "aaaa1111_samples.csv").delete()
        File(dir, "aaaa1111.json").delete()
        repo.deleteSamplesForTrip("aaaa1111")
        assertEquals(listOf("readings file", "samples file", "JSON file", "database"), manager.missingParts("aaaa1111", 10))
        assertThrows(java.io.IOException::class.java) { CsvExporter.readTransactionsFromCsv(dir, mustBeComplete = true) }
        Unit
    }

    @Test fun `copies in the database are removed, altitude is kept, and never below the file`() = runBlocking {
        save("aaaa1111", live(1..20))
        save("other111", live(1..20))
        val rows = repo.getSamplesForTrip("aaaa1111")
        repeat(2) { n -> repo.insertSamples(rows.map { it.copy(id = 0, quality = "RESTORED", altitudeM = 250.0.takeIf { n == 0 }) }) }
        assertEquals(120, repo.sampleCountForTrip("aaaa1111"))
        assertTrue(runCatching { repo.removeRepeatedSamples("aaaa1111", 60) }.isFailure)
        assertEquals("rolled back", 120, repo.sampleCountForTrip("aaaa1111"))
        assertEquals(80, repo.removeRepeatedSamples("aaaa1111", 40))
        val left = repo.getSamplesForTrip("aaaa1111")
        assertEquals(rows.map { it.timestampUtc to it.rawHex }, left.map { it.timestampUtc to it.rawHex })
        assertTrue(left.all { it.altitudeM == 250.0 })
        assertEquals("other trips untouched", 40, repo.sampleCountForTrip("other111"))
        assertEquals(0, repo.removeRepeatedSamples("other111", 40))
    }
}
