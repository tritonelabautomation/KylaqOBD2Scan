package com.example

import com.example.analysis.TripFuelSummary
import com.example.analysis.TripFuelSummary.SamplePoint
import com.example.backup.BackupContents
import com.example.data.AtomicFiles
import com.example.data.CsvExporter
import com.example.model.SynchronizedSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Faults measured on the owner's October 2026 trips. */
class FuelDataIntegrityTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun sample(i: Int) = SynchronizedSample(
        timestampUtc = "2026-10-13T08:00:%02d.000+05:30".format(i % 60), timestampMonotonic = 0L, fuelRateGs = 0.5
    )

    @Test
    fun `a file being rewritten is never seen half finished`() {
        val trip = File(folder.root, "session_a").apply { mkdirs() }
        val file = File(trip, "a_samples.csv")
        CsvExporter.exportSynchronizedSamplesToCsv(file, List(5000) { sample(it) })
        val complete = file.readText()
        var looks = 0
        val watched = object : AbstractList<SynchronizedSample>() {
            override val size = 5000
            override fun get(index: Int): SynchronizedSample {
                if (index % 1000 == 999) {
                    looks++
                    assertEquals(complete, file.readText())
                    assertEquals(listOf(file), BackupContents.pick(folder.root, File(folder.root, "none")))
                }
                return sample(index)
            }
        }
        CsvExporter.exportSynchronizedSamplesToCsv(file, watched)
        assertEquals(5, looks)
        assertEquals(complete, file.readText())
    }

    @Test
    fun `a failed rewrite keeps the old file and leaves no temporary one`() {
        val file = File(folder.root, "x.csv").apply { writeText("old") }
        assertTrue(runCatching { AtomicFiles.write(file) { it.writeText("ha"); error("killed") } }.isFailure)
        assertEquals("old", file.readText())
        assertEquals(1, folder.root.listFiles()!!.size)
    }

    @Test
    fun `the samples column is named by its real unit and old files read the same`() {
        val new = File(folder.root, "b_samples.csv")
        CsvExporter.exportSynchronizedSamplesToCsv(new, listOf(sample(1)))
        assertTrue("fuel_rate_g_s" in new.readText())
        assertFalse("fuel_rate_L_h" in new.readText())
        val old = File(folder.root, "c_samples.csv").apply { writeText(new.readText().replace("fuel_rate_g_s", "fuel_rate_L_h")) }
        assertEquals(0.5, CsvExporter.readSamplesFromCsv(new).single().fuelRateGs!!, 1e-9)
        assertEquals(0.5, CsvExporter.readSamplesFromCsv(old).single().fuelRateGs!!, 1e-9)
        val manual = File(folder.root, "manual_1_samples.csv").apply { writeText(old.readText()) }
        assertEquals(0.5 * 745 / 3600, CsvExporter.readSamplesFromCsv(manual).single().fuelRateGs!!, 1e-9)
    }

    /** One hour at 60 km/h and 0.745 g/s (= 3.6 L/h), read every 5 s, without the given minutes. */
    private fun drive(gapMinutes: Int) = (0..3600 step 5)
        .filterNot { it > 1200 && it < 1200 + gapMinutes * 60 }
        .flatMap {
            val t = 1_791_000_000_000L + it * 1000L
            listOf(SamplePoint("0D", t, 60.0), SamplePoint("9D", t, 0.745), SamplePoint("A6", t, 4000 + it / 60.0))
        }

    @Test
    fun `a dropout does not make the car look more economical`() {
        val full = TripFuelSummary.summarize(drive(0))
        assertEquals(60 / 3.6, full.kmPerLiter!!, 0.05)
        val dropped = TripFuelSummary.summarize(drive(15))
        assertEquals("the odometer distance stays", 60.0, dropped.distanceKm, 0.01)
        assertEquals(full.kmPerLiter!!, dropped.kmPerLiter!!, 0.05)
    }
}
