package com.example.analysis

import com.example.analysis.FullTankCheck.Row
import com.example.analysis.FullTankCheck.Verdict
import com.example.data.FuelLogCodec.FuelEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullTankCheckTest {

    private fun fill(ms: Long, litres: Double, odo: Double?, partial: Boolean = false, over: Boolean? = null) =
        FuelEntry(ms, "2026-12-01", litres, 100.0, odo, "S", "X95", "", partial = partial, overfilledAfterAutoCut = over)

    /** Steady 60 km/h at [lh] litres per hour, one value of each every 6 seconds. */
    private fun drive(startMs: Long, fromKm: Double, toKm: Double, lh: Double): List<Row> {
        val steps = ((toKm - fromKm) * 10).toInt()
        return (0..steps).flatMap { i ->
            val t = startMs + i * 6_000L
            listOf(Row(t, "01A6", fromKm + i * 0.1), Row(t + 10, "019D", lh * 0.745 / 3.6))
        }
    }

    private fun compare(entries: List<FuelEntry>, vararg trips: List<Row>) = runBlocking {
        FullTankCheck.compare(entries) { from, to, each -> trips.filter { t -> t.last().tsMs >= from && t.first().tsMs <= to }.forEach(each) }
    }

    @Test fun theFactorIsPumpedOverCalculated() {
        // 300 km at 60 km/h and 4 l/h = 20 l calculated, 22 l pumped.
        val r = compare(listOf(fill(1, 30.0, 1000.0), fill(100_000_000, 22.0, 1300.0)), drive(1_000, 1000.0, 1300.0, 4.0))
        assertEquals(Verdict.USED, r.tanks.single().verdict)
        assertEquals(20.0, r.tanks.single().appL, 0.05)
        assertEquals(1.10, r.factor!!, 0.005)
    }

    @Test fun onlyTheKilometresBetweenTheTwoFillsCount() {
        // One long trip with the first fill in the middle of it.
        val r = compare(listOf(fill(1, 30.0, 1100.0), fill(100_000_000, 20.0, 1400.0)), drive(1_000, 1000.0, 1500.0, 4.0))
        assertEquals(300.0, r.tanks.single().recordedKm, 0.3)
        assertEquals(1.0, r.factor!!, 0.005)
    }

    @Test fun aLostPartOfTheDriveMakesTheTankUnusable() {
        val r = compare(listOf(fill(1, 30.0, 1000.0), fill(100_000_000, 22.0, 1300.0)), drive(1_000, 1000.0, 1200.0, 4.0))
        assertEquals(Verdict.NOT_ENOUGH_RECORDED, r.tanks.single().verdict)
        assertNull(r.factor)
    }

    @Test fun aLostLinkInsideATripIsNotCountedAsRecorded() {
        val rows = drive(1_000, 1000.0, 1100.0, 4.0) + drive(20_000_000, 1200.0, 1300.0, 4.0)
        val (km, litres) = FullTankCheck.recorded(rows, 1000.0, 1300.0)
        assertEquals(200.0, km, 0.3)
        assertEquals(200.0 / 60 * 4, litres, 0.05)
    }

    @Test fun aSmallGapIsCorrectedByTheRecordedShare() {
        // 291 of 300 km recorded: the pumped litres are scaled to the same share.
        val r = compare(listOf(fill(1, 30.0, 1000.0), fill(100_000_000, 20.0, 1300.0)), drive(1_000, 1000.0, 1291.0, 4.0))
        assertEquals(1.0, r.factor!!, 0.005)
    }

    @Test fun partialFillsAreAddedAndOverfilledTanksAreLeftOut() {
        val trip = drive(1_000, 1000.0, 1300.0, 4.0)
        val r = compare(listOf(fill(1, 30.0, 1000.0), fill(50, 8.0, 1150.0, partial = true), fill(100_000_000, 12.0, 1300.0)), trip)
        assertEquals(1.0, r.factor!!, 0.005)
        val over = compare(listOf(fill(1, 30.0, 1000.0), fill(100_000_000, 20.0, 1300.0, over = true)), trip)
        assertEquals(Verdict.OVERFILLED, over.tanks.single().verdict)
        assertNull(over.factor)
    }

    @Test fun aWrongReceiptIsNotUsed() {
        val r = compare(listOf(fill(1, 30.0, 1000.0), fill(100_000_000, 40.0, 1300.0)), drive(1_000, 1000.0, 1300.0, 4.0))
        assertEquals(Verdict.IMPLAUSIBLE, r.tanks.single().verdict)
        assertNull(r.factor)
        assertTrue(compare(listOf(fill(1, 30.0, 1000.0))).tanks.isEmpty())
    }
}
