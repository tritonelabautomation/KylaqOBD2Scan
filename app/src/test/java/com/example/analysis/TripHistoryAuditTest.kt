package com.example.analysis

import com.example.data.SessionRecoveryPolicy
import org.junit.Assert.*
import org.junit.Test

class TripHistoryAuditTest {
    private val t = 1_700_000_000_000L
    private fun trip(id: String, start: Long, end: Long?, a: Double?, b: Double?, title: String = id) =
        TripHistoryAudit.Trip(id, title, t + start, end?.let { t + it }, a, b)

    @Test fun `gap and 120 minute boundary compare chronological endpoints`() {
        val first = trip("a", 0, 60_000, 100.0, 110.0)
        val second = trip("b", 60_000 + 120 * 60_000L, 122 * 60_000L, 145.0, 150.0)
        val third = trip("c", 122 * 60_000L + 120 * 60_000L + 1, 250 * 60_000L, 150.0, 160.0)
        val audit = TripHistoryAudit.audit(listOf(third, first, second))
        assertEquals("a", audit["b"]?.continuationOf)
        assertEquals(35.0, audit["b"]!!.gap!!.toOdo - audit["b"]!!.gap!!.fromOdo, 0.001)
        assertNull(audit["c"]?.continuationOf)
        assertTrue(SessionRecoveryPolicy.isResumable(120 * 60_000L))
        assertFalse(SessionRecoveryPolicy.isResumable(120 * 60_000L + 1))
    }

    @Test fun `merged overlaps are only suspects and do not create artificial gaps`() {
        val parent = trip("m", 0, 2000, 100.0, 150.0, "Merged Run 1")
        val child = trip("leg", 500, 1500, 110.0, 140.0)
        val next = trip("next", 3000, 4000, 155.0, 160.0)
        val audit = TripHistoryAudit.audit(listOf(child, next, parent))
        assertEquals("m", audit["leg"]?.possibleMergedParent)
        assertEquals(5.0, audit["next"]!!.gap!!.toOdo - audit["next"]!!.gap!!.fromOdo, 0.001)
    }

    @Test fun `unknown endpoints never invent a gap or duplicate`() {
        val audit = TripHistoryAudit.audit(listOf(trip("a", 0, null, null, null), trip("b", 5000, 6000, 3.0, 4.0)))
        assertNull(audit["b"]?.gap)
        assertNull(audit["b"]?.continuationOf)
        assertNull(audit["b"]?.possibleMergedParent)
    }
    @Test fun `sequential legs group through inclusive 120 minute window and keep later run separate`() {
        val a = trip("a", 0, 60_000, 100.0, 110.0)
        val b = trip("b", 60_000 + 120 * 60_000L, 122 * 60_000L, 110.0, 120.0)
        val c = trip("c", 122 * 60_000L + 1000, 123 * 60_000L, 120.0, 130.0)
        val d = trip("d", 123 * 60_000L + 120 * 60_000L + 1, 250 * 60_000L, 130.0, 140.0)
        val audit = TripHistoryAudit.audit(listOf(a, b, c, d))
        val groups = TripHistoryAudit.journeys(listOf("a", "b", "c", "d"), audit)
        assertEquals(listOf("a", "b", "c"), groups["a"])
        assertEquals(listOf("d"), groups["d"])
    }

    @Test fun `possible duplicate remains independently visible for review`() {
        val groups = TripHistoryAudit.journeys(listOf("m", "leg"), mapOf(
            "leg" to TripHistoryAudit.Finding(continuationOf = "m", possibleMergedParent = "m")
        ))
        assertEquals(listOf("m"), groups["m"])
        assertEquals(listOf("leg"), groups["leg"])
    }

    @Test fun `cross day odometer gap reports screenshot values`() {
        val first = trip("dec6", 0, 60_000, 7153.0, 7169.8)
        val second = trip("dec7", 15 * 60 * 60_000L, 16 * 60 * 60_000L, 7219.6, 7250.7)
        val gap = TripHistoryAudit.audit(listOf(second, first))["dec7"]!!.gap!!
        assertEquals(49.8, gap.toOdo - gap.fromOdo, 0.001)
    }

    @Test fun `overlap does not assert a gap between those trips`() {
        val a = trip("a", 0, 5000, 100.0, 110.0)
        val b = trip("b", 3000, 6000, 130.0, 140.0)
        assertNull(TripHistoryAudit.audit(listOf(a, b))["b"]?.gap)
    }

    @Test fun `two separate legs inside merged time and odometer range are both candidates`() {
        val parent = trip("merged", 0, 200_000, 7000.0, 7050.0, "Merged Run 1")
        val first = trip("leg1", 0, 100_000, 7000.0, 7020.0)
        val second = trip("leg2", 100_001, 200_000, 7020.0, 7050.0)
        val result = TripHistoryAudit.audit(listOf(second, parent, first))
        assertEquals("merged", result["leg1"]?.possibleMergedParent)
        assertEquals("merged", result["leg2"]?.possibleMergedParent)
        assertNull(result["merged"]?.possibleMergedParent)
    }

    @Test fun `matching odometer alone and missing readings do not prove duplicate`() {
        val parent = trip("merged", 0, 200_000, 7000.0, 7050.0, "Merged Run 1")
        val otherDay = trip("other", 86_400_000, 86_500_000, 7000.0, 7050.0)
        val noOdo = trip("unknown", 1_000, 2_000, null, null)
        val audit = TripHistoryAudit.audit(listOf(parent, otherDay, noOdo))
        assertNull(audit["other"]?.possibleMergedParent)
        assertNull(audit["unknown"]?.possibleMergedParent)
    }

}
