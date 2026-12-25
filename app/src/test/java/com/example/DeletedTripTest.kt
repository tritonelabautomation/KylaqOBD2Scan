package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.DeletedTrips
import com.example.data.RawLogManager
import com.example.data.RecordTime
import com.example.data.RecordingManager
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

/** A deleted trip can be brought back complete for 30 days. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeletedTripTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val repo = TripRepository(context)
    private val rawLogs = File(context.filesDir, "raw_logs")
    private lateinit var manager: RecordingManager

    @Before fun setup() {
        File(context.filesDir, "recordings").deleteRecursively()
        rawLogs.deleteRecursively(); rawLogs.mkdirs()
        runBlocking { repo.deleteAllTrips() }
        manager = RecordingManager(context, RawLogManager(rawLogs), repo)
    }

    private suspend fun trip(rows: Int): String {
        val id = manager.startRecording()!!.sessionId
        repeat(rows) { i ->
            val t = System.currentTimeMillis() + i
            manager.recordTransaction(TransactionRecord(
                timestampUtc = RecordTime.stamp(t), timestampMonotonic = t, direction = Direction.RX, canRxId = "7E8", requestHex = "010C",
                responseHex = "410C0F28", service = "01", pid = "0C", rawPayload = "0F28", decodedParameter = "RPM", decodedValue = 970.0,
                decodedValueDisplay = "970", unit = "rpm", responseStatus = ResponseStatus.OK
            ))
        }
        manager.stopRecording()
        return id
    }

    private fun dir(id: String) = File(manager.recordingsDir, "session_$id")

    @Test fun `a deleted trip is hidden and comes back complete`() = runBlocking {
        val id = trip(30)
        assertTrue(repo.markDeleted(id, System.currentTimeMillis()))
        assertTrue(repo.getAllTrips().isEmpty())
        assertTrue(id in repo.hiddenTripIds())
        assertTrue(dir(id).isDirectory)

        assertTrue(repo.restoreDeleted(id))
        assertEquals(listOf(id), repo.getAllTrips().map { it.id })
        assertEquals(30, repo.sampleCountForTrip(id))
        assertTrue(manager.missingParts(id, 30).isEmpty())
    }

    @Test fun `only trips older than 30 days are removed for good`() = runBlocking {
        val old = trip(5); val fresh = trip(5); val kept = trip(5)
        val now = System.currentTimeMillis()
        repo.markDeleted(old, now - 30L * 86_400_000L)
        repo.markDeleted(fresh, now - 29L * 86_400_000L)
        assertEquals(1, manager.removeExpiredTrips(now))
        assertNull(repo.getTripById(old))
        assertFalse(dir(old).exists())
        assertEquals(5, repo.sampleCountForTrip(fresh))
        assertTrue(dir(fresh).isDirectory)
        assertEquals(listOf(kept), repo.getAllTrips().map { it.id })
    }

    @Test fun `a merged trip and its originals are not touched by this`() = runBlocking {
        val a = trip(5); val b = trip(5)
        repo.linkMergedChildren(a, listOf(b))
        assertFalse("has originals behind it", repo.markDeleted(a, 1L))
        assertFalse("is behind a merged trip", repo.markDeleted(b, 1L))
        assertFalse(repo.restoreDeleted(b))
        assertEquals(0, manager.removeExpiredTrips(System.currentTimeMillis()))
        assertEquals(a, repo.getTripById(b)!!.mergedIntoId)
    }

    @Test fun `the mark is never confused with a trip id`() {
        assertNull(DeletedTrips.deletedAt(null))
        assertNull(DeletedTrips.deletedAt("trip_a1b2"))
        assertEquals(5L, DeletedTrips.deletedAt(DeletedTrips.mark(5L)))
        assertEquals(30, DeletedTrips.daysLeft(0L, 1000L))
        assertEquals(1, DeletedTrips.daysLeft(0L, 29L * 86_400_000L))
    }
}
