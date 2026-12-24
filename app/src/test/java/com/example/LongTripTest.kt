package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.CsvExporter
import com.example.data.RawLogManager
import com.example.data.RecordTime
import com.example.data.RecordingManager
import com.example.data.SessionJsonReader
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

/** Whole days of driving: every reading is saved, in little memory, and the end of a cut trip comes back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LongTripTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val repo = TripRepository(context)
    private val rawLogs = File(context.filesDir, "raw_logs")
    private lateinit var manager: RecordingManager
    private val pids = listOf("0C", "0D", "9D", "42", "0B", "04", "05", "2F", "A6", "0F", "11", "62", "46", "33")

    @Before fun setup() {
        File(context.filesDir, "recordings").deleteRecursively()
        rawLogs.deleteRecursively(); rawLogs.mkdirs()
        runBlocking { repo.deleteAllTrips() }
        manager = RecordingManager(context, RawLogManager(rawLogs), repo)
    }

    private fun saved(id: String, end: String = "_transactions.csv") = File(manager.recordingsDir, "session_$id/$id$end")
    private fun rowsIn(f: File) = SessionJsonReader.countTransactionRows(f)

    /** Row [i] of a drive with 640 rows per minute: request, answer, request, answer ... */
    private fun row(i: Int, t0: Long): TransactionRecord {
        val t = t0 + i * 94L
        val pid = pids[(i / 2) % pids.size]
        val rx = i % 2 == 1
        val v = when (pid) { "0C" -> 1500.0; "0D" -> 80.0; "2F" -> 60.0; "42" -> 14.1; "A6" -> 9000.0 + i / 6000; else -> 40.0 }
        return TransactionRecord(
            timestampUtc = RecordTime.stamp(t), timestampMonotonic = t, direction = if (rx) Direction.RX else Direction.TX,
            canTxId = "7E0", canRxId = if (rx) "7E8" else "", requestHex = "01$pid", responseHex = if (rx) "41${pid}0F28" else "",
            service = "01", pid = pid, rawPayload = if (rx) "0F28" else "", decodedParameter = "Value $pid",
            decodedValue = if (rx) v else null, decodedValueDisplay = if (rx) "$v" else "", unit = if (rx) "x" else ""
        )
    }

    /** A drive in the journal, as if the app had just been killed. */
    private fun journal(id: String, rows: Int, t0: Long) {
        val meta = RecordingMetadata(sessionId = id, sessionName = "Long run", startTimeUtc = RecordTime.stamp(t0))
        manager.journal.open(meta); manager.journal.close()
        var acc = SynchronizedSample(timestampUtc = "", timestampMonotonic = 0L)
        java.io.FileWriter(manager.journal.txFile(id), true).buffered().use { tx ->
            java.io.FileWriter(manager.journal.sampleFile(id), true).buffered().use { smp ->
                for (i in 0 until rows) {
                    val r = row(i, t0)
                    tx.append(CsvExporter.transactionRow(id, r)).append("\n")
                    acc = RecordingManager.mergeSample(acc, r).copy(altitudeM = 500.0)
                    smp.append(CsvExporter.sampleRow(acc)).append("\n")
                }
            }
        }
    }

    private fun longAgo(rows: Int) = System.currentTimeMillis() - rows * 94L - 5 * 3_600_000L

    private fun assertComplete(id: String, rows: Int) = runBlocking {
        assertEquals("readings file", rows, rowsIn(saved(id)))
        assertEquals("samples file", rows, rowsIn(saved(id, "_samples.csv")))
        assertEquals("database", rows, repo.sampleCountForTrip(id))
        assertTrue("JSON", saved(id, ".json").length() > 0)
        assertEquals("COMPLETED", repo.getTripById(id)!!.status)
    }

    /** Leaves only [mb] MB of the heap free. */
    private fun fillMemory(mb: Int): List<ByteArray> {
        System.gc(); Thread.sleep(200)
        val rt = Runtime.getRuntime()
        val free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        val take = free / 1_000_000 - mb
        return List((take / 10).toInt().coerceAtLeast(0)) { ByteArray(10_000_000) }
    }

    private fun size() = System.getProperty("LONG_ROWS")?.toInt() ?: System.getenv("LONG_ROWS")?.toInt() ?: 100_000

    @Test fun `a long trip after a kill is saved completely`() = runBlocking {
        val n = size()
        journal("aaaa0001", n, longAgo(n))
        val held = fillMemory(if (n > 100_000) 10_000 else 120)
        val began = System.currentTimeMillis()
        manager.recoverUnfinishedSessions()
        println("LONG recover $n rows: ${System.currentTimeMillis() - began} ms")
        assertComplete("aaaa0001", n)
        assertEquals(0.0, repo.getTripById("aaaa0001")!!.maxAltitudeM!! - 500.0, 0.01)
        assertTrue(held.size >= 0)
    }

    @Test fun `a long trip is saved completely at the stop`() = runBlocking {
        val n = size()
        val id = manager.startRecording()!!.sessionId
        val t0 = longAgo(n)
        java.io.FileWriter(manager.journal.txFile(id), true).buffered().use { tx ->
            for (i in 0 until n) tx.append(CsvExporter.transactionRow(id, row(i, t0))).append("\n")
        }
        val held = fillMemory(if (n > 100_000) 10_000 else 120)
        val began = System.currentTimeMillis()
        val rec = manager.stopRecording()
        println("LONG stop $n rows: ${System.currentTimeMillis() - began} ms")
        assertEquals(n, rec!!.transactionCount)
        assertComplete(id, n)
        assertTrue(held.size >= 0)
    }

    /** Saves a whole trip, then cuts its files the way older versions left them. */
    private fun savedOnlyInPart(id: String, all: Int, kept: Int, t0: Long) = runBlocking {
        journal(id, all, t0)
        manager.recoverJournalSession(id, null)
        for (end in listOf("_transactions.csv", "_samples.csv")) {
            val f = saved(id, end)
            f.writeText(f.readLines().take(kept + 1).joinToString("\n") + "\n")
        }
        manager.rebuildRoomTripFromDisk(id)
        assertEquals(kept, repo.sampleCountForTrip(id))
    }

    @Test fun `the lost end comes back from the journal and the name stays`() = runBlocking {
        val id = "bbbb0001"
        savedOnlyInPart(id, 5000, 1500, longAgo(5000))
        manager.journal.markFinished(id, System.currentTimeMillis())
        manager.loadSavedRecordings()
        manager.renameRecording(id, "Trip to the coast")
        manager.recoverUnfinishedSessions()
        assertComplete(id, 5000)
        assertEquals("Trip to the coast", repo.getTripById(id)!!.title)
        assertNull("nothing left to do", manager.recoverUnfinishedSessions())
        assertComplete(id, 5000)
    }

    @Test fun `the lost end comes back from the raw log when the journal is gone`() = runBlocking {
        val id = "bbbb0002"
        val t0 = longAgo(6000)
        savedOnlyInPart(id, 6000, 2000, t0)
        manager.journal.discard(id)
        val log = RawLogManager(rawLogs)
        log.startFileLogging(id)
        for (i in 0 until 6000) {
            val r = row(i, t0)
            val rx = r.direction == Direction.RX
            log.onRawLog(r.timestampUtc, r.timestampMonotonic, !rx, if (rx) "7E8" else null, if (rx) "0441${r.pid}0F28" else "01${r.pid}", "OK")
        }
        log.stopFileLogging()
        val before = saved(id).readLines()
        manager.recoverUnfinishedSessions()
        // The raw log gives the answers back; requests carry no values.
        assertComplete(id, 2000 + 2000)
        assertEquals("the saved part is unchanged", before, saved(id).readLines().take(before.size))
        assertEquals(t0 + 5999 * 94L, repo.getTripById(id)!!.endTimestamp!!)
        assertEquals("altitude of the first part is kept", 500.0, repo.getTripById(id)!!.maxAltitudeM!!, 0.01)
        assertNull(manager.recoverUnfinishedSessions())
        assertComplete(id, 4000)
    }

    @Test fun `a raw log that was put aside becomes a trip`() = runBlocking {
        val id = "bbbb0004"
        val log = RawLogManager(rawLogs)
        val t0 = longAgo(600)
        log.startFileLogging(id)
        for (i in 1 until 600 step 2) {
            val r = row(i, t0)
            log.onRawLog(r.timestampUtc, r.timestampMonotonic, false, "7E8", "0441${r.pid}0F28", "OK")
        }
        manager.archiveUnrecoverableRawLog(log.stopFileLogging()!!)
        manager.recoverUnfinishedSessions()
        assertComplete(id, 300)
    }

    @Test fun `a complete trip with fewer rows is left alone`() = runBlocking {
        val id = "bbbb0003"
        journal(id, 1000, longAgo(1000))
        manager.recoverJournalSession(id, null)
        // Rows removed in the middle on purpose, for example readings that were stored twice.
        val f = saved(id)
        f.writeText(f.readLines().filterIndexed { i, _ -> i == 0 || i % 4 != 2 }.joinToString("\n") + "\n")
        val left = f.readText()
        manager.journal.markFinished(id, System.currentTimeMillis())
        assertNull(manager.recoverUnfinishedSessions())
        assertEquals(left, f.readText())
    }

    @Test fun `a trip that cannot be written stays in the journal until it can`() = runBlocking {
        val id = manager.startRecording()!!.sessionId
        val t0 = longAgo(400)
        for (i in 0 until 400) manager.recordTransaction(row(i, t0))
        // A folder in the place of the file: writing it fails like on a full phone.
        val blocked = saved(id)
        File(blocked, "x").mkdirs()
        manager.stopRecording()
        assertFalse(manager.journal.finishedFile(id).exists())
        assertEquals(400, rowsIn(manager.journal.txFile(id)))
        assertTrue(manager.autoStopNotice.value!!.contains("not saved completely"))

        manager.recoverUnfinishedSessions()
        assertEquals("kept while it still fails", 400, rowsIn(manager.journal.txFile(id)))
        blocked.deleteRecursively()
        manager.recoverUnfinishedSessions()
        assertComplete(id, 400)
    }

    @Test fun `every fuel stop of one long trip is found once`() {
        val rows = mutableListOf<com.example.analysis.SinceRefuelStats.Row>()
        var t = 1_790_000_000_000L
        var level = 95.0
        fun drive(minutes: Int, used: Double) {
            repeat(minutes * 10) {
                rows += com.example.analysis.SinceRefuelStats.Row(t, "010C", 1800.0)
                rows += com.example.analysis.SinceRefuelStats.Row(t + 100, "010D", 80.0)
                level -= used / (minutes * 10)
                rows += com.example.analysis.SinceRefuelStats.Row(t + 200, "012F", level)
                t += 6_000
            }
        }
        fun stand(seconds: Int, answers: Boolean) {
            repeat(seconds / 6) {
                if (answers) {
                    rows += com.example.analysis.SinceRefuelStats.Row(t, "010C", 0.0)
                    rows += com.example.analysis.SinceRefuelStats.Row(t + 100, "010D", 0.0)
                    rows += com.example.analysis.SinceRefuelStats.Row(t + 200, "012F", level)
                }
                t += 6_000
            }
        }
        drive(240, 70.0); stand(300, false); level = 92.0      // ignition off at the pump
        drive(60, 15.0); stand(1200, false)                    // tea, no fuel
        drive(180, 50.0); stand(120, true); level = 90.0; stand(60, true)   // ignition on at the pump
        drive(200, 60.0); stand(240, true); level = 88.0       // the gauge moves only after the restart
        drive(30, 8.0)
        val events = com.example.analysis.RefuelSessionScan.scan(rows).events
        assertEquals(events.toString(), 3, events.size)
        listOf(25.0, 27.0, 30.0).zip(events).forEach { (level, e) -> assertEquals(level, e.levelBeforePct, 0.5) }
        assertTrue(events.all { it.levelAfterPct > 85.0 })
        assertEquals(3, events.map { it.windowEndMs }.toSet().size)
    }
}
