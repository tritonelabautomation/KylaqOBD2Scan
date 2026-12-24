package com.example.backup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.example.data.RecordingManager
import com.example.data.ZipExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Google Drive backup WITHOUT OAuth — the Fuelio-style sync that actually works out of the box.
 *
 * Credential Manager sign-in needs an OAuth Web Client ID registered in Google Cloud Console
 * (one-time manual setup). The Storage Access Framework needs nothing: the system picker opens
 * the user's Drive (triggering the normal Google account chooser if the Drive app is signed out),
 * the user selects a folder once, and we keep a persistable permission to read/write backup ZIPs
 * there forever. Send, restore and auto-backup all run through this client.
 */
object DriveBackupClient {

    data class BackupFile(val name: String, val uri: Uri, val sizeBytes: Long, val modifiedMs: Long)

    /** Lists existing backup ZIPs in the chosen Drive folder, newest first. */
    fun listBackups(context: Context, treeUri: Uri): List<BackupFile> =
        runCatching {
            if (!hasPersistedPermission(context, treeUri)) {
                return emptyList()
            }
            DocumentFile.fromTreeUri(context, treeUri)
                ?.listFiles()
                ?.filter { it.isFile && (it.name ?: "").endsWith(".zip") }
                ?.map { BackupFile(it.name ?: "backup.zip", it.uri, it.length(), it.lastModified()) }
                ?.sortedByDescending { it.modifiedMs }
                ?: emptyList()
        }.getOrDefault(emptyList())

    /** Checks whether persistable read/write URI permission is currently held on this device. */
    fun hasPersistedPermission(context: Context, uri: Uri): Boolean =
        runCatching {
            val targetStr = uri.toString().trimEnd('/')
            context.contentResolver.persistedUriPermissions.any {
                val pStr = it.uri.toString().trimEnd('/')
                (it.isReadPermission || it.isWritePermission) && (it.uri == uri || pStr == targetStr)
            }
        }.getOrDefault(false)

    /** Outcome of one upload. [verified] = read back from the folder with the same size and SHA-256. */
    data class SentBackup(val name: String, val sizeBytes: Long, val trips: Int, val verified: Boolean)

    /** What a full read of a backup ZIP found. [error] null = every byte readable, checksums right. */
    data class ZipCheck(val sizeBytes: Long, val sha256: String, val trips: Int, val error: String?)

    /** Waits before each read-back: Drive may need a moment before it returns a new file. */
    internal var confirmDelaysMs = longArrayOf(0, 3_000, 7_000, 15_000, 30_000)

    /** A copy that is still wrong after this long is not "still arriving" any more. */
    internal var giveUpAfterMs = 10 * 60_000L

    /**
     * Zips every recording, the raw logs and the app data snapshot (fuel ledger, car pool,
     * expenses, settings - see [AppDataSnapshot]), writes the ZIP into the chosen Drive folder and
     * reads it back to compare size and SHA-256.
     *
     * A copy that fails is deleted again, so it cannot stay behind as an empty file. A copy that
     * could not be confirmed is kept and reported as not verified; [recheck] settles it later.
     *
     * The journal working directory is excluded on purpose (owner 2026-09-21, "duplicate entry"):
     * finished trips live in the session folders and a drive in progress is covered by its raw log.
     */
    suspend fun sendBackup(context: Context, treeUri: Uri, recordingManager: RecordingManager): SentBackup =
        withContext(Dispatchers.IO) {
            val tree = DocumentFile.fromTreeUri(context, treeUri)
                ?: error("Drive folder is no longer accessible - pick it again.")
            val startedMs = System.currentTimeMillis()
            val stamp = com.example.data.RecordTime.format("yyyyMMdd-HHmmss", startedMs)
            val name = "kylaq-obd-backup-$stamp.zip"
            // Left behind by uploads that failed in earlier versions.
            context.cacheDir.listFiles().orEmpty()
                .filter { it.name.startsWith("kylaq-obd-backup-") && it.name.endsWith(".zip") }
                .forEach { it.delete() }
            val cacheZip = File(context.cacheDir, name)
            val snapshotFile = File(context.cacheDir, AppDataSnapshot.FILE_NAME)
            try {
                val files = BackupContents.pick(
                    recordingManager.recordingsDir, File(context.filesDir, "raw_logs")
                ).toMutableList()
                // Crash journal (owner 2026-09-20): the reason for a crash reaches Drive even if
                // the phone never opens cleanly again. Restore ignores the crash_* names.
                files += com.example.data.CrashJournal.journalDir(context).listFiles().orEmpty().filter { it.isFile }
                // Best-effort: a snapshot failure must not cost the owner their recordings.
                runCatching { PrefsSnapshotter.writeToFile(context, snapshotFile) }.onSuccess { files += it }

                ZipExporter.createTripZip(cacheZip, files)
                val packed = java.util.zip.ZipFile(cacheZip).use { z -> z.entries().asSequence().map { it.name }.toSet() }
                val missing = files.map { it.name }.toSet() - packed
                check(missing.isEmpty()) { "${missing.size} file(s) did not get into the backup, e.g. ${missing.first()}" }
                val (size, sha) = cacheZip.inputStream().use { digest(it) }
                val trips = BackupContents.tripCount(packed.toList())

                val doc = tree.createFile("application/zip", name)
                    ?: error("Drive refused to create $name - pick the folder again if this repeats.")
                val receipt = BackupReceipts.Receipt(
                    doc.uri.toString(), treeUri.toString(), name, size, sha, trips, startedMs,
                    BackupReceipts.State.UPLOADING
                )
                BackupReceipts.put(context, receipt)
                try {
                    context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                        cacheZip.inputStream().use { it.copyTo(out) }
                    } ?: error("Drive folder is not writable")
                } catch (e: Exception) {
                    // If it cannot be deleted now (no network), the receipt stays and recheck() retries.
                    if (runCatching { doc.delete() }.getOrDefault(false)) BackupReceipts.remove(context, receipt.uri)
                    throw e
                }
                var verified = false
                for (wait in confirmDelaysMs) {
                    kotlinx.coroutines.delay(wait)
                    if (readBack(context, doc.uri) == size to sha) { verified = true; break }
                }
                BackupReceipts.put(
                    context,
                    receipt.copy(state = if (verified) BackupReceipts.State.VERIFIED else BackupReceipts.State.UNCONFIRMED)
                )
                SentBackup(name, size, trips, verified)
            } finally {
                cacheZip.delete()
                snapshotFile.delete()
            }
        }

    /**
     * Settles uploads that were cut off or not confirmed. A copy that reads back correctly becomes
     * verified. One that is still wrong after [giveUpAfterMs] is deleted - only ever a file this
     * phone created. One that cannot be read right now (offline) is left for the next time.
     *
     * @return start time of the newest backup in [treeUri] confirmed here, or null.
     */
    suspend fun recheck(context: Context, treeUri: String?): Long? = withContext(Dispatchers.IO) {
        var newest: Long? = null
        for (r in BackupReceipts.all(context).filter { it.state != BackupReceipts.State.VERIFIED }) {
            val uri = Uri.parse(r.uri)
            val copy = readBack(context, uri) ?: continue
            if (copy == r.sizeBytes to r.sha256) {
                BackupReceipts.put(context, r.copy(state = BackupReceipts.State.VERIFIED))
                if (r.treeUri == treeUri) newest = maxOf(newest ?: 0L, r.startedMs)
            } else if (System.currentTimeMillis() - r.startedMs > giveUpAfterMs) {
                val gone = runCatching { DocumentFile.fromSingleUri(context, uri)?.delete() }.getOrNull() == true
                if (gone) BackupReceipts.remove(context, r.uri)
            }
        }
        newest
    }

    /** Reads a whole backup from Drive: every entry with its checksum, the trip count and the hash. */
    suspend fun checkBackup(context: Context, uri: Uri): ZipCheck = withContext(Dispatchers.IO) {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val names = mutableListOf<String>()
        var size = 0L
        var tail = ByteArray(0)
        val counting = { input: java.io.InputStream ->
            object : java.io.FilterInputStream(input) {
                override fun read(): Int = super.read().also { if (it >= 0) seen(byteArrayOf(it.toByte()), 0, 1) }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) seen(b, off, it) }
                private fun seen(b: ByteArray, off: Int, len: Int) {
                    size += len
                    md.update(b, off, len)
                    tail = (tail + b.copyOfRange(maxOf(off, off + len - ZIP_END_SIZE), off + len)).takeLast(ZIP_END_SIZE).toByteArray()
                }
            }
        }
        val problem = try {
            val input = context.contentResolver.openInputStream(uri) ?: error("Drive did not open the file")
            counting(input).use { stream ->
                val zip = java.util.zip.ZipInputStream(stream)
                val buffer = ByteArray(65536)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    while (zip.read(buffer) >= 0) Unit
                    names += entry.name
                }
                while (stream.read(buffer) >= 0) Unit
            }
            when {
                size == 0L -> "the file is empty"
                names.isEmpty() -> "it is not a readable ZIP"
                // A file cut off between two entries reads without an error; only the end record
                // of the ZIP says how many files there should be.
                filesPromised(tail) != (names.size and 0xFFFF) -> "it is cut off: only ${names.size} file(s) arrived"
                else -> null
            }
        } catch (e: Exception) {
            if (size == 0L) "the file could not be read (${e.message})" else "it is damaged or incomplete (${e.message})"
        }
        ZipCheck(size, md.digest().toHex(), BackupContents.tripCount(names), problem)
    }

    private const val ZIP_END_SIZE = 22

    /** Entry count in the ZIP end record, or null when the file does not end with one. */
    private fun filesPromised(tail: ByteArray): Int? {
        val signature = byteArrayOf(0x50, 0x4b, 0x05, 0x06)
        if (tail.size < ZIP_END_SIZE || !tail.copyOf(4).contentEquals(signature)) return null
        return (tail[10].toInt() and 0xFF) or ((tail[11].toInt() and 0xFF) shl 8)
    }

    /** Size and SHA-256 of what the folder returns now, or null when it cannot be read. */
    private fun readBack(context: Context, uri: Uri): Pair<Long, String>? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { digest(it) }
    }.getOrNull()

    private fun digest(input: java.io.InputStream): Pair<Long, String> {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var size = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            md.update(buffer, 0, n)
            size += n
        }
        return size to md.digest().toHex()
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}
