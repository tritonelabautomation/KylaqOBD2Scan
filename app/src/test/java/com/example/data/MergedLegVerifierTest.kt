package com.example.data

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MergedLegVerifierTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun row(id: String, sec: Int, pid: String = "0C", value: String = "970.000", mono: Long = 1791800372000L + sec * 1000L, status: String = "OK") =
        "$id,2026-10-12T15:49:%02d.967+05:30,$mono,RX,7E8,01$pid,41${pid}0F28,01,$pid,Name,41${pid}0F28,$value,rpm,$status,".format(sec)

    private fun file(name: String, vararg rows: String): File =
        tmp.newFile(name).apply { writeText((listOf(CsvExporter.TRANSACTIONS_HEADER) + rows).joinToString("\n") + "\n") }

    @Test fun allReadingsPresentEvenWithNewIdUptimeAndNumberFormat() {
        val leg = file("a", row("a", 1, value = "970", mono = 5_000), row("a", 2))
        val merged = file("m", row("m", 1), row("m", 2), row("m", 3))
        val r = MergedLegVerifier.verify(leg, merged)
        assertTrue("$r", r.allReadingsInMerged)
        assertEquals(2, r.readings)
    }

    @Test fun aMissingReadingIsFoundWithItsTime() {
        val r = MergedLegVerifier.verify(file("a", row("a", 1), row("a", 2)), file("m", row("m", 1), row("m", 3)))
        assertFalse(r.allReadingsInMerged)
        assertEquals(1, r.missing)
        assertTrue(r.firstMissing!!.contains("15:49:02"))
    }

    @Test fun aChangedValueOrStatusIsNotTheSameReading() {
        val merged = file("m", row("m", 1))
        assertEquals(1, MergedLegVerifier.verify(file("a", row("a", 1, value = "971.000")), merged).missing)
        assertEquals(1, MergedLegVerifier.verify(file("b", row("b", 1, status = "TIMEOUT")), merged).missing)
    }

    @Test fun aRepeatedReadingMustBeThereAsOften() {
        assertEquals(1, MergedLegVerifier.verify(file("a", row("a", 1), row("a", 1)), file("m", row("m", 1))).missing)
    }

    @Test fun adapterNoiseWithoutTimeAndValueIsIgnoredButAValueWithoutTimeIsNot() {
        val merged = file("m", row("m", 1))
        // Row taken from the owner's drive of 2026-10-13.
        val r = MergedLegVerifier.verify(file("a", row("a", 1), "a,01,0,RX,,NO CAN FRAMES,x,NO_DATA,,,,,,OK,"), merged)
        assertTrue("$r", r.allReadingsInMerged)
        assertFalse(MergedLegVerifier.verify(file("b", row("b", 1), "b,01,0,RX,7E8,010C,410C0F28,01,0C,Name,410C0F28,970.000,rpm,OK,"), merged).allReadingsInMerged)
    }

    @Test fun damagedEmptyAbsentOrSameFilesNeverAllowDeleting() {
        val ok = file("m", row("m", 1))
        assertFalse(MergedLegVerifier.verify(file("cut", row("a", 1), "a,2026-10-12T15"), ok).allReadingsInMerged)
        assertFalse(MergedLegVerifier.verify(file("empty"), ok).allReadingsInMerged)
        assertFalse(MergedLegVerifier.verify(File(tmp.root, "none"), ok).allReadingsInMerged)
        assertFalse(MergedLegVerifier.verify(ok, File(tmp.root, "none")).allReadingsInMerged)
        assertFalse(MergedLegVerifier.verify(ok, ok).allReadingsInMerged)
    }

    /** The answer of [row] as the raw log rebuild writes it: other time, payload without its header. */
    private fun rebuilt(sec: Int, shiftMs: Int, value: String = "970.000") =
        "r,2026-10-12T15:49:%02d.%03d+05:30,0,RX,7E8,010C,410C0F28,01,0C,Name,0F28,$value,rpm,OK,".format(sec, 967 + shiftMs)

    @Test fun aTripRebuiltFromTheRawLogIsFoundDespiteAFewMilliseconds() {
        val merged = file("m", row("m", 1), row("m", 2), row("m", 3))
        val r = MergedLegVerifier.verify(file("a", rebuilt(1, -20), rebuilt(2, 14), row("a", 3)), merged)
        assertTrue("$r", r.allReadingsInMerged)
        assertEquals(2, r.closeInTime)
    }

    @Test fun theToleranceIsSmallAndNeverHidesAnotherValueOrARepeat() {
        val merged = file("m", row("m", 1))
        assertEquals(1, MergedLegVerifier.verify(file("far", rebuilt(1, -51)), merged).missing)
        assertEquals(1, MergedLegVerifier.verify(file("value", rebuilt(1, -20, "971.000")), merged).missing)
        val twice = MergedLegVerifier.verify(file("twice", rebuilt(1, -20), rebuilt(1, -10)), merged)
        assertEquals(1, twice.missing)
        assertTrue(twice.firstMissing!!.contains("15:49:01"))
        // The exact copy uses the only row; the shifted one stays missing.
        assertEquals(1, MergedLegVerifier.verify(file("both", rebuilt(1, -20), row("a", 1)), merged).missing)
    }

    @Test fun overlappingTripsAreNoticedBeforeMerging() {
        fun overlap(t: List<Pair<Long, Long>>) = com.example.ui.screens.tripsOverlapInTime(t)
        assertTrue(overlap(listOf(100L to 900L, 100L to 300L)))
        assertTrue(overlap(listOf(500L to 600L, 100L to 900L, 1000L to 1100L)))
        assertFalse(overlap(listOf(900L to 1200L, 100L to 900L)))
    }

    @Test fun theCheckTextIsReadable() {
        assertEquals("Comparing every reading\u2026", com.example.ui.screens.mergedLegCheckText(null))
    }
}
