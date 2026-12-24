package com.example

import com.example.check.TripCheck
import com.example.check.TripCheckRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.ZoneOffset

class TripCheckTest {

    @get:Rule
    val folder = TemporaryFolder()
    private val id = "abcd1234"

    private fun stamp(s: Int) = Instant.ofEpochSecond(1_791_000_000L + s).atOffset(ZoneOffset.ofHoursMinutes(5, 30))
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSxxx"))

    /** 20 minutes at 60 km/h and 5 L/h, every value each [every] seconds. */
    private fun trip(every: Int = 6, samplesUntil: Int = 1200, without: IntRange = -1..-1): File {
        val dir = folder.newFolder()
        val tx = StringBuilder(com.example.data.CsvExporter.TRANSACTIONS_HEADER + "\n")
        val sm = StringBuilder(com.example.data.CsvExporter.SAMPLES_HEADER + "\n")
        for (s in 0..1200 step every) {
            if (s in without) continue
            for ((pid, v) in listOf("0D" to 60.0, "9D" to 1.035, "A6" to 4000 + s / 60.0)) {
                tx.append("$id,${stamp(s)},${s}000,RX,7E8,01$pid,41$pid,01,$pid,x,00,$v,u,OK,\n")
            }
            if (s <= samplesUntil) sm.append("${stamp(s)},,60.0,,,,,,,,1.035,,,,,\n")
        }
        File(dir, "${id}_transactions.csv").writeText(tx.toString())
        File(dir, "${id}_samples.csv").writeText(sm.toString())
        File(dir, "$id.json").writeText("{\n}\n")
        return dir
    }

    private fun problems(dir: File, stored: Int? = null) = TripCheck.check(dir, id, stored).problems

    @Test
    fun `a good trip has no problems`() {
        val r = TripCheck.check(trip(), id, 603)
        assertEquals(emptyList<String>(), r.problems)
        assertTrue(r.facts.toString(), r.facts.any { "12.0 km/L" in it })
    }

    @Test
    fun `an adapter message is not a damaged row but half a row is`() {
        val dir = trip()
        val tx = File(dir, "${id}_transactions.csv")
        tx.appendText("$id,01,0,RX,,NO CAN FRAMES,x,NO_DATA,,,,,,OK,\n")
        assertEquals(emptyList<String>(), problems(dir))
        tx.appendText("$id,2026-10-13T0\n")
        assertEquals(listOf("1 damaged rows"), problems(dir))
    }

    @Test
    fun `cut-off and missing files are found`() {
        assertEquals(listOf("samples file ends 10 min before the trip"), problems(trip(samplesUntil = 600)))
        val cut = trip()
        File(cut, "${id}_samples.csv").let { it.writeText(it.readText().dropLast(9)) }
        File(cut, "$id.json").writeText("{ \"a\": [")
        assertEquals(listOf("samples file is cut off", "JSON file is cut off"), problems(cut))
        assertEquals(listOf("transactions file is missing"), problems(folder.newFolder()))
    }

    @Test
    fun `doubled and missing database rows are found`() {
        assertEquals(listOf("readings are doubled in the database (1206 for 603 rows)"), problems(trip(), 1206))
        assertEquals(listOf("no readings in the database"), problems(trip(), 0))
    }

    @Test
    fun `readings stored twice in the file are found, also a few ms apart`() {
        for (shift in listOf(0, 20)) {
            val dir = trip()
            val tx = File(dir, "${id}_transactions.csv")
            val lines = tx.readLines()
            tx.writeText(lines.flatMapIndexed { i, l ->
                if (i in 1..300) listOf(l, l.replaceFirst(".000+", ".%03d+".format(shift))) else listOf(l)
            }.joinToString("\n", postfix = "\n").let { t ->
                (listOf(lines[0]) + t.lines().drop(1).filter { it.isNotBlank() }.sortedBy { it.split(",")[1] }).joinToString("\n", postfix = "\n")
            })
            assertEquals(listOf("300 readings are in the trip twice"), problems(dir))
        }
    }

    @Test
    fun `slow logging and dropouts are found`() {
        assertTrue(problems(trip(every = 12)).any { "speed is logged only every 12.0 s" == it })
        assertEquals(listOf("no data for 5 min"), problems(trip(without = 301..599)))
    }

    @Test
    fun `the report holds results only and none without problems`() {
        assertNull(TripCheckRunner.buildReport(emptyList()))
        val text = TripCheckRunner.buildReport(listOf(TripCheck.check(trip(samplesUntil = 600), id, null)))!!
        assertTrue("PROBLEM: samples file ends 10 min before the trip" in text)
        assertFalse("no dates", Regex("20\\d\\d-\\d\\d").containsMatchIn(text))
        assertFalse("no odometer", "4000" in text || "4020" in text)
    }

    @Test
    fun `a refused report says why`() {
        val refusal = { code: Int -> com.example.crash.GithubCrashUploader.refusal(code) }
        assertNull(refusal(201))
        assertTrue("expired" in refusal(401)!!)
        assertTrue("may not create issues" in refusal(403)!!)
        for (code in listOf(302, 404, 410, 422, 500)) assertTrue("$code" in refusal(code)!!)
    }

    @Test
    fun `blocks in the wrong order are reported but not as repeated readings, gaps or distance`() {
        val dir = trip()
        val tx = File(dir, "${id}_transactions.csv")
        val l = tx.readLines()
        val half = 1 + (l.size - 1) / 6 * 3
        tx.writeText((listOf(l[0]) + l.subList(half, l.size) + l.subList(1, half)).joinToString("\n", postfix = "\n"))
        val r = TripCheck.check(dir, id, null)
        assertEquals(r.problems.toString(), 1, r.problems.size)
        assertTrue("out of time order" in r.problems[0])
        assertTrue(r.facts.toString(), r.facts.any { it.startsWith("time jumps 1 times: back 20 min at minute") })
    }
}
