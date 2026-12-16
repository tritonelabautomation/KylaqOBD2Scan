package com.example.data

import com.example.data.db.entities.TripEntity
import com.example.model.RecordingMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TripPresentationTest {
    private fun trip(
        id: String,
        mergedIntoId: String? = null,
        startOdometerKm: Double? = null,
        endOdometerKm: Double? = null,
        durationSeconds: Long = 0,
        sampleCount: Int = 0
    ) = TripEntity(
        id = id,
        title = id,
        startTimeUtc = "2026-01-01T00:00:00Z",
        mergedIntoId = mergedIntoId,
        startOdometerKm = startOdometerKm,
        endOdometerKm = endOdometerKm,
        durationSeconds = durationSeconds,
        sampleCount = sampleCount
    )

    @Test fun parentOnlyHistoryHidesLinkedLegsButKeepsOrdinaryTrips() {
        val rows = listOf(trip("parent"), trip("leg-a", "parent"), trip("ordinary"), trip("leg-b", "parent"))
        assertEquals(listOf("parent", "ordinary"), TripPresentation.parentsOnly(rows).map { it.id })
        assertEquals(listOf("leg-a", "leg-b"), TripPresentation.childrenOf(rows, "parent").map { it.id })
    }

    @Test fun listIncludesRoomOnlyParentsAndFileOnlyLegacyRunsButNotMergedChildren() {
        val parent = trip("parent", startOdometerKm = 100.0, endOdometerKm = 104.0)
        val child = trip("child", "parent", startOdometerKm = 104.0, endOdometerKm = 108.0)
        val fileOnly = SavedRecording(
            metadata = RecordingMetadata(sessionId = "file-only", sessionName = "Legacy ZIP", vehicle = "Kylaq", startTimeUtc = "2026-02-01T00:00:00Z"),
            transactionCount = 2,
            transactionCsvFile = File("tx.csv"), samplesCsvFile = File("samples.csv"),
            jsonFile = File("session.json"), rawLogFile = null
        )
        val items = TripListItems.build(listOf(parent, child), listOf(fileOnly))
        assertEquals(setOf("parent", "file-only"), items.map { it.id }.toSet())
        assertEquals(2, items.first { it.id == "parent" }.legCount)
        assertEquals(100.0, items.first { it.id == "parent" }.startOdometerKm!!, 0.0)
        assertEquals(108.0, items.first { it.id == "parent" }.endOdometerKm!!, 0.0)
        assertNull(items.first { it.id == "file-only" }.startOdometerKm)
    }

    @Test fun missingOrInvalidOdometerIsNotInventedAsZero() {
        assertEquals("--", TripPresentation.formatOdometer(null))
        assertEquals("--", TripPresentation.formatOdometer(Double.NaN))
        assertEquals("--", TripPresentation.formatOdometer(-1.0))
        assertEquals("--", TripPresentation.formatOdometerDelta(100.0, null))
        assertEquals("--", TripPresentation.formatOdometerDelta(200.0, 100.0))
        assertTrue(TripPresentation.formatOdometer(1234.5).contains("1,234.5"))
        assertTrue(TripPresentation.formatOdometerDelta(10.0, 15.5).contains("5.5"))
    }

    @Test fun missingFirstLegOdometerDoesNotBorrowAReadingFromALaterLeg() {
        val parent = trip("parent", startOdometerKm = null, endOdometerKm = 104.0)
        val child = trip("child", "parent", startOdometerKm = 104.0, endOdometerKm = 108.0)
        val summary = TripConsolidation.summarize(parent, listOf(child))
        assertNull(summary.startOdometerKm)
        assertEquals(108.0, summary.endOdometerKm!!, 0.0)
    }

    @Test fun consolidatedSummaryUsesRetainedChildDataWithoutChangingParentMetrics() {
        val parent = trip("parent", startOdometerKm = 150.0, endOdometerKm = 154.0, durationSeconds = 60, sampleCount = 4)
        val child = trip("child", "parent", startOdometerKm = 154.0, endOdometerKm = 158.0, durationSeconds = 120, sampleCount = 8)
        val summary = TripConsolidation.summarize(parent, listOf(child, trip("unrelated")))
        assertEquals(2, summary.legCount)
        assertEquals(180L, summary.totalDurationSeconds)
        assertEquals(12, summary.totalSamples)
        assertEquals(150.0, summary.startOdometerKm!!, 0.0)
        assertEquals(158.0, summary.endOdometerKm!!, 0.0)
        assertEquals(60L, parent.durationSeconds) // Original parent metrics are untouched.
    }
}
