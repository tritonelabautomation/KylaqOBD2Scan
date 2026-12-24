package com.example.scheduler

import com.example.model.DefaultPidDefinitions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Simulates the poll loop with the 28 PIDs and request times of the owner's recorded drives. */
class PollPlannerTest {
    private val polled = listOf(
        "01A6", "0107", "010E", "0144", "0143", "0145", "012F", "010C", "010D", "0111", "0149", "014A", "0162", "019D",
        "0104", "010B", "0105", "010F", "01A4", "0151", "0142", "0146", "0133", "013C", "012E", "0103", "0163", "0167"
    )
    private val candidates = polled.map { id ->
        val d = DefaultPidDefinitions.getDefaults().first { it.id == id }
        PollPlanner.Candidate(id, maxOf(d.defaultIntervalMs, d.priority.floorMs))
    }

    /** Longest gap per PID over 5 minutes. */
    private fun longestGaps(requestMs: Long, slowPid: String? = null): Map<String, Long> {
        val planner = PollPlanner()
        val last = HashMap<String, Long>()
        val worst = HashMap<String, Long>()
        var now = 1_000L
        while (now < 301_000L) {
            val c = planner.next(candidates, now)
            if (c == null) { now += 10L; continue }
            planner.markPolled(c.id, now)
            last[c.id]?.let { worst[c.id] = maxOf(worst[c.id] ?: 0L, now - it) }
            last[c.id] = now
            now += if (c.id == slowPid) 1_800L else requestMs
        }
        assertEquals("every PID is polled", polled.toSet(), worst.keys)
        println("request=$requestMs ms: " + worst.toSortedMap())
        return worst
    }

    @Test
    fun ownersAdapterReadsRpmAndSpeedAboutOncePerSecond() {
        val gaps = longestGaps(208L)
        assertTrue("$gaps", gaps.getValue("010C") <= 1_300L && gaps.getValue("010D") <= 1_300L)
        // Fuel rate drives the mileage figures: not slower than the 5.9 s of the old order.
        assertTrue("$gaps", gaps.getValue("019D") <= 5_900L)
        // Trip analysis ignores gaps above 15 s.
        assertTrue("$gaps", gaps.values.max() <= 15_000L)
    }

    @Test
    fun fasterAdapterSpeedsEverythingUpByItself() {
        val slow = longestGaps(208L)
        val fast = longestGaps(50L)
        assertTrue("$fast", fast.getValue("010C") <= 350L && fast.getValue("010D") <= 350L)
        polled.forEach { assertTrue("$it ${slow[it]} -> ${fast[it]}", fast.getValue(it) <= slow.getValue(it)) }
    }

    @Test
    fun onAVeryFastAdapterNoPidIsAskedBeforeItsInterval() {
        val planner = PollPlanner()
        val last = HashMap<String, Long>()
        for (now in 1_000L..61_000L step 5L) {
            val c = planner.next(candidates, now) ?: continue
            last[c.id]?.let { assertTrue(c.id, now - it >= c.intervalMs) }
            last[c.id] = now
            planner.markPolled(c.id, now)
        }
    }

    @Test
    fun aPidThatTimesOutDoesNotStarveTheOthers() {
        val gaps = longestGaps(208L, slowPid = "0163")
        assertTrue("$gaps", gaps.getValue("010C") <= 3_000L)
        assertTrue("$gaps", gaps.values.max() <= 20_000L)
    }

    @Test
    fun rpmAndSpeedAloneAlternateAndNothingDueGivesNull() {
        val planner = PollPlanner()
        val two = candidates.filter { it.id in PollPlanner.LEAD_PIDS }
        val order = (0 until 6).map { i -> planner.next(two, 1_000L + i * 208L)!!.id.also { planner.markPolled(it, 1_000L + i * 208L) } }
        assertEquals(setOf("010C", "010D"), order.toSet())
        assertTrue("$order", order.count { it == "010C" } in 2..4)
        assertNull(planner.next(emptyList(), 5_000L))
        planner.markPolled("010C", 9_000L); planner.markPolled("010D", 9_000L)
        assertNull(planner.next(two, 9_010L))
    }

    @Test
    fun pauseShrinksOnlyForAnAdapterThatAnswersFast() {
        assertEquals(30L, PollPlanner.pauseMs(30L, null))
        assertEquals("owner's adapter keeps today's pause", 30L, PollPlanner.pauseMs(30L, 160L))
        assertEquals(10L, PollPlanner.pauseMs(30L, 35L))
        assertEquals(10L, PollPlanner.pauseMs(10L, 160L))
    }
}
