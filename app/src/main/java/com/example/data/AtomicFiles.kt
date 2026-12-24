package com.example.data

import java.io.File

/**
 * Writes a file so that nobody ever sees half of it: the content goes to a temporary neighbour,
 * which takes the real name only when it is complete.
 *
 * A real backup (2026-10-13) held a samples file that ended an hour before the drive did, because
 * the backup copied it while recovery was still rewriting it.
 */
object AtomicFiles {

    const val TEMP_SUFFIX = ".writing"

    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * One writer at a time per file: recovery and a normal stop may write the same trip. Not one
     * lock for all, or saving a trip would wait for a large backup ZIP.
     */
    fun write(dest: File, block: (File) -> Unit) = synchronized(locks.getOrPut(dest.path) { Any() }) {
        dest.parentFile?.mkdirs()
        val temp = File(dest.path + TEMP_SUFFIX)
        try {
            block(temp)
            check(temp.renameTo(dest)) { "Could not replace ${dest.name}" }
        } finally {
            temp.delete() // no-op after the rename
        }
    }
}
