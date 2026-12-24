package com.example.data

import com.example.model.Direction
import com.example.model.TransactionRecord

/** Puts the rows of several trips in time order. A reading that more than one trip holds is kept once. */
object MergedReadings {
    class Combined(val rows: List<TransactionRecord>, val repeated: Int)

    /**
     * @param trips rows per trip, with [TransactionRecord.timestampMonotonic] as epoch ms.
     *
     * The same answer of the same computer in two trips at most [MergedLegVerifier.TOLERANCE_MS] apart is one
     * reading: a trip rebuilt from the raw log stamps it a few ms apart. Requests and errors must have the same
     * time. Repeats inside ONE trip are never touched.
     */
    fun combine(trips: List<List<TransactionRecord>>): Combined {
        val all = trips.flatMapIndexed { i, rows -> rows.map { i to it } }.sortedBy { it.second.timestampMonotonic }
        val kept = ArrayList<TransactionRecord>(all.size)
        val last = HashMap<String, Pair<Long, Int>>()
        for ((trip, tx) in all) {
            val answer = tx.direction == Direction.RX && tx.responseHex.isNotBlank()
            val key = if (answer) "${tx.canRxId}|${tx.responseHex.replace(" ", "").uppercase()}"
            else "${tx.direction}|${tx.canTxId}|${tx.canRxId}|${tx.requestHex}|${tx.responseHex}|${tx.pid}"
            val before = last[key]
            val tolerance = if (answer) MergedLegVerifier.TOLERANCE_MS else 0L
            if (before != null && before.second != trip && tx.timestampMonotonic - before.first <= tolerance) continue
            last[key] = tx.timestampMonotonic to trip
            kept += tx
        }
        return Combined(kept, all.size - kept.size)
    }
}
