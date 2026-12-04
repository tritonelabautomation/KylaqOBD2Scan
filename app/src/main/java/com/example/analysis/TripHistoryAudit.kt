package com.example.analysis

/** Metadata-only audit. Candidates are warnings, never proof that telemetry is identical. */
object TripHistoryAudit {
    const val CONTINUATION_WINDOW_MS = 120 * 60_000L
    const val GAP_THRESHOLD_KM = 0.5

    data class Trip(
        val id: String, val title: String, val startMs: Long, val endMs: Long?,
        val startOdo: Double?, val endOdo: Double?
    )
    data class Gap(val fromOdo: Double, val toOdo: Double, val afterMs: Long, val beforeMs: Long)
    data class Finding(val gap: Gap? = null, val continuationOf: String? = null, val possibleMergedParent: String? = null)

    /** View-only groups: keeps every leg intact and never folds overlapping duplicate candidates.
     * [ids] should be in chronological order. Missing/ambiguous predecessors remain independent. */
    fun journeys(ids: List<String>, findings: Map<String, Finding>): Map<String, List<String>> {
        val known = ids.toSet()
        val rootById = mutableMapOf<String, String>()
        val groups = linkedMapOf<String, MutableList<String>>()
        for (id in ids.distinct()) {
            val finding = findings[id]
            val previous = finding?.continuationOf
            val root = if (finding?.possibleMergedParent == null && previous != null && previous in known)
                rootById[previous] ?: id else id
            rootById[id] = root
            groups.getOrPut(root) { mutableListOf() }.add(id)
        }
        return groups
    }

    fun audit(trips: List<Trip>): Map<String, Finding> {
        val sorted = trips.sortedWith(compareBy<Trip> { it.startMs }.thenBy { it.id })
        val parents = sorted.filter { it.title.startsWith("Merged Run", ignoreCase = true) }
        val duplicateCandidates = mutableMapOf<String, String>()
        for (trip in sorted) {
            if (trip.title.startsWith("Merged Run", ignoreCase = true)) continue
            val end = trip.endMs ?: continue
            val startOdo = trip.startOdo ?: continue
            val endOdo = trip.endOdo ?: continue
            if (end < trip.startMs || endOdo < startOdo) continue
            val parent = parents.filter { p ->
                p.id != trip.id && p.endMs != null && p.startOdo != null && p.endOdo != null &&
                    p.endMs >= p.startMs && p.endOdo >= p.startOdo &&
                    trip.startMs >= p.startMs - 2_000L && end <= p.endMs + 2_000L &&
                    startOdo >= p.startOdo - 0.2 && endOdo <= p.endOdo + 0.2
            }.minByOrNull { it.endMs!! - it.startMs }
            if (parent != null) duplicateCandidates[trip.id] = parent.id
        }
        val result = mutableMapOf<String, Finding>()
        var previous: Trip? = null
        for (trip in sorted) {
            val parent = duplicateCandidates[trip.id]
            if (parent != null) {
                result[trip.id] = Finding(possibleMergedParent = parent)
                continue // never let a possible duplicate manufacture a gap
            }
            val prev = previous
            val prevEnd = prev?.endMs
            val wait = if (prevEnd != null && trip.startMs >= prevEnd) trip.startMs - prevEnd else null
            val gap = if (wait != null && prev?.endOdo != null && trip.startOdo != null &&
                trip.startOdo - prev.endOdo >= GAP_THRESHOLD_KM) {
                Gap(prev.endOdo, trip.startOdo, prevEnd!!, trip.startMs)
            } else null
            result[trip.id] = Finding(gap = gap,
                continuationOf = if (wait != null && wait <= CONTINUATION_WINDOW_MS) prev?.id else null)
            if (trip.endMs != null && trip.endMs >= trip.startMs &&
                (previous?.endMs == null || trip.endMs > previous.endMs!!)) previous = trip
        }
        return result
    }
}
