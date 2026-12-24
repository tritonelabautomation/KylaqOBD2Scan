package com.example.scheduler

/**
 * Decides which PID the serial poll loop asks for next.
 *
 * The loop used to walk every due PID before returning to RPM and speed. On the owner's adapter
 * (0.21 s per request, 28 PIDs) every PID was always due, so RPM and speed were read only every 5.9 s.
 *
 * There is no adapter table: the plan follows the time requests really take. A slow adapter keeps RPM and
 * speed fresh and stretches the rest in proportion to their intervals; on a fast one every PID simply
 * reaches its configured interval.
 *
 * Not thread safe: owned by the one poll loop.
 */
class PollPlanner {
    data class Candidate(val id: String, val intervalMs: Long)

    private val lastPollMs = HashMap<String, Long>()
    private val othersSinceLead = HashMap<String, Int>()

    /** The PID to ask for now, or null when nothing is due. */
    fun next(candidates: List<Candidate>, nowMs: Long): Candidate? {
        val due = candidates.filter { c -> lastPollMs[c.id]?.let { nowMs - it >= c.intervalMs } ?: true }
        val (leads, others) = due.partition { it.id in LEAD_PIDS }
        val lead = leads.filter { (othersSinceLead[it.id] ?: OTHERS_PER_ROUND) >= OTHERS_PER_ROUND }.maxByOrNull { overdue(it, nowMs) }
        return lead ?: others.maxByOrNull { overdue(it, nowMs) } ?: leads.maxByOrNull { overdue(it, nowMs) }
    }

    fun markPolled(id: String, nowMs: Long) {
        lastPollMs[id] = nowMs
        if (id in LEAD_PIDS) othersSinceLead[id] = 0
        else LEAD_PIDS.forEach { othersSinceLead[it] = (othersSinceLead[it] ?: OTHERS_PER_ROUND) + 1 }
    }

    /** Age relative to the interval. The clamp stops very short or long intervals from starving the others. */
    private fun overdue(c: Candidate, nowMs: Long): Double {
        val last = lastPollMs[c.id] ?: return Double.MAX_VALUE
        val weightMs = if (c.id in FUEL_PIDS) FUEL_WEIGHT_MS else c.intervalMs.coerceIn(MIN_WEIGHT_MS, MAX_WEIGHT_MS)
        return (nowMs - last).toDouble() / weightMs
    }

    companion object {
        /** RPM and speed. */
        val LEAD_PIDS = setOf("010C", "010D")
        /** Fuel rate: every mileage figure depends on it. */
        private val FUEL_PIDS = setOf("015E", "019D")
        const val OTHERS_PER_ROUND = 3
        private const val FUEL_WEIGHT_MS = 300L
        private const val MIN_WEIGHT_MS = 400L
        private const val MAX_WEIGHT_MS = 800L
        private const val MIN_PAUSE_MS = 10L

        /** Pause between requests: the mode's own pause, shortened only for an adapter that answers fast. */
        fun pauseMs(modePauseMs: Long, replyMs: Long?): Long =
            if (replyMs == null || modePauseMs <= MIN_PAUSE_MS) modePauseMs
            else (replyMs / 4).coerceIn(MIN_PAUSE_MS, modePauseMs)
    }
}
