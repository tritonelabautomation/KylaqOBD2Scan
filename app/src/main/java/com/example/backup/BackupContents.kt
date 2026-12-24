package com.example.backup

import java.io.File
import java.util.zip.ZipFile

/** Chooses the files of a full backup: everything once, nothing twice. Pure JVM. */
object BackupContents {

    /**
     * Every recording file and raw log, except:
     *  - the journal working directory (see DriveBackupClient);
     *  - `<id>_bundle.zip` when every file inside it is also in the folder - restore rebuilds it;
     *  - `raw_log_<id>.txt` when the trip folder holds the same bytes as `<id>_raw.txt` - restore
     *    puts it back from there.
     * Together these were about half of a real backup.
     */
    fun pick(recordingsDir: File, rawLogsDir: File): List<File> {
        val journalPrefix = File(recordingsDir, "journal").path + File.separator
        val trips = recordingsDir.walkTopDown()
            .filter { it.isFile && !it.path.startsWith(journalPrefix) }
            .filterNot { it.name.endsWith(com.example.data.AtomicFiles.TEMP_SUFFIX) }
            .filterNot { isRedundantBundle(it) }
            .toList()
        val rawLogs = rawLogsDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith(BackupLayout.RAW_LOG_PREFIX) }
            .filterNot { log ->
                val id = BackupLayout.sessionIdOf(log.name)
                id != null && sameBytes(log, File(File(recordingsDir, "session_$id"), "${id}_raw.txt"))
            }
        return trips + rawLogs
    }

    /** Trips a list of backup file names holds. */
    fun tripCount(names: List<String>): Int =
        BackupLayout.groupBySession(names).keys.count { it.isNotBlank() }

    private fun isRedundantBundle(file: File): Boolean {
        if (BackupLayout.kindOf(file.name) != BackupLayout.Kind.BUNDLE_ZIP) return false
        return runCatching {
            ZipFile(file).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toList()
                names.isNotEmpty() && names.all { File(file.parentFile, it).length() > 0 }
            }
        }.getOrDefault(false)
    }

    private fun sameBytes(a: File, b: File): Boolean {
        if (!b.isFile || a.length() != b.length()) return false
        a.inputStream().buffered().use { x ->
            b.inputStream().buffered().use { y ->
                while (true) {
                    val p = x.read()
                    if (p != y.read()) return false
                    if (p < 0) return true
                }
            }
        }
    }
}
