package com.example.data

/**
 * A deleted trip stays on the phone for [KEEP_DAYS] days. It is hidden the same way as the original
 * trips behind a merged one: the parent column of its database row holds this mark instead of a trip id.
 */
object DeletedTrips {
    const val KEEP_DAYS = 30
    private const val PREFIX = "deleted:"

    fun mark(nowMs: Long): String = "$PREFIX$nowMs"

    /** When the trip was deleted, or null when [mergedIntoId] is empty or names a merged trip. */
    fun deletedAt(mergedIntoId: String?): Long? = mergedIntoId?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.toLongOrNull()

    fun daysLeft(deletedMs: Long, nowMs: Long): Int =
        (KEEP_DAYS - (nowMs - deletedMs) / 86_400_000L).toInt().coerceIn(0, KEEP_DAYS)

    fun expired(mergedIntoId: String?, nowMs: Long): Boolean =
        deletedAt(mergedIntoId)?.let { nowMs - it >= KEEP_DAYS * 86_400_000L } ?: false
}
