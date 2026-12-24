package com.example

import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupReceipts
import com.example.backup.CloudBackupManager
import com.example.backup.DriveBackupClient
import com.example.data.RawLogManager
import com.example.data.RecordingManager
import com.example.data.SettingsRepository
import com.example.data.ZipExporter
import com.example.data.db.TripRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.ZipFile

/** Stand-in for the Google Drive folder: can refuse a copy or lose its data. */
class FakeDriveProvider : DocumentsProvider() {
    enum class Mode { OK, WRITE_FAILS, LOSES_DATA, OFFLINE }
    companion object {
        var mode = Mode.OK
        lateinit var dir: File
    }
    private val cols = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
    )
    private fun row(c: MatrixCursor, id: String) {
        val f = if (id == "root") dir else File(dir, id)
        val mime = if (id == "root") Document.MIME_TYPE_DIR else "application/zip"
        c.addRow(arrayOf<Any>(id, f.name, mime, f.length(), f.lastModified(), 0xff))
    }
    override fun onCreate() = true
    override fun queryRoots(p: Array<out String>?): Cursor = MatrixCursor(arrayOf("root_id"))
    override fun queryDocument(id: String, p: Array<out String>?): Cursor = MatrixCursor(cols).also { row(it, id) }
    override fun queryChildDocuments(id: String, p: Array<out String>?, s: String?): Cursor =
        MatrixCursor(cols).also { c -> dir.listFiles()!!.forEach { row(c, it.name) } }
    override fun isChildDocument(a: String, b: String) = true
    override fun createDocument(parent: String, mime: String, name: String): String {
        File(dir, name).createNewFile()
        return name
    }
    override fun deleteDocument(id: String) { File(dir, id).delete() }
    override fun openDocument(id: String, m: String, s: CancellationSignal?): ParcelFileDescriptor {
        val write = m.contains("w")
        if (mode == Mode.OFFLINE || (mode == Mode.WRITE_FAILS && write)) throw FileNotFoundException("no network")
        val target = if (mode == Mode.LOSES_DATA && write) File(dir.parentFile, "lost.bin") else File(dir, id)
        return ParcelFileDescriptor.open(target, ParcelFileDescriptor.parseMode(m))
    }
}

/**
 * A backup counts only when the Drive folder returns the same bytes (owner 2026-12-24: "many trips
 * like backuped in drive just empty folder with name and no space ... hash checking something").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VerifiedDriveBackupTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val repo = TripRepository(context)
    private val rawLogs = File(context.filesDir, "raw_logs").apply { mkdirs() }
    private val recordings = RecordingManager(context, RawLogManager(rawLogs), repo)
    private val settings = SettingsRepository(context)
    private val cloud = CloudBackupManager(context, settings, recordings)
    private val tree: Uri = DocumentsContract.buildTreeDocumentUri("fake.drive", "root")
    private val drive = File(context.filesDir.parentFile, "drive")
    private val oldDelays = DriveBackupClient.confirmDelaysMs
    private val oldGiveUp = DriveBackupClient.giveUpAfterMs

    @Before
    fun setUp() {
        drive.deleteRecursively(); drive.mkdirs()
        FakeDriveProvider.dir = drive
        FakeDriveProvider.mode = FakeDriveProvider.Mode.OK
        val info = ProviderInfo().apply {
            authority = "fake.drive"; exported = true; grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"; writePermission = readPermission
        }
        Robolectric.buildContentProvider(FakeDriveProvider::class.java).create(info)
        DriveBackupClient.confirmDelaysMs = longArrayOf(0)
        settings.connectGoogleAccount("first@example.com")
        settings.linkDriveFolder(tree.toString())
        trip("aaaa1111"); trip("bbbb2222")
    }

    @After
    fun tearDown() {
        DriveBackupClient.confirmDelaysMs = oldDelays
        DriveBackupClient.giveUpAfterMs = oldGiveUp
    }

    private fun trip(id: String) {
        val dir = File(recordings.recordingsDir, "session_$id").apply { mkdirs() }
        val rows = (0 until 50).joinToString("\n") {
            "$id,2026-10-12T07:55:${"%02d".format(it)}.000+05:30,${1000L + it},RX,7E8,010D,410D2A,01,0D,Vehicle Speed,2A,${it}.0,km/h,OK,"
        }
        File(dir, "${id}_transactions.csv").writeText(
            "session_id,timestamp_utc,timestamp_monotonic_ms,direction,can_id,request_hex,response_hex,service,pid,parameter,raw_payload,decoded_value,unit,status,error\n$rows\n"
        )
        File(dir, "$id.json").writeText("""{"sessionMetadata":{"sessionId":"$id","sessionName":"Trip $id","startTimeUtc":"2026-10-12T07:55:00.000+05:30"}}""")
        File(dir, "${id}_raw.txt").writeText("raw $id")
        listOf("csv", "gpx", "kml").forEach { File(dir, "${id}_route.$it").writeText("route $it $id") }
        ZipExporter.createTripZip(File(dir, "${id}_bundle.zip"), dir.listFiles()!!.toList())
        File(rawLogs, "raw_log_$id.txt").writeText("raw $id")
    }

    private fun run(block: suspend () -> Unit) = runBlocking(Dispatchers.IO) { block() }
    private fun onDrive() = drive.listFiles()!!.toList()

    @Test
    fun `a complete copy is verified and only then counts as backed up`() = run {
        val before = System.currentTimeMillis()
        val result = cloud.performBackupNow()
        assertTrue(result.message, result.success)
        assertEquals(2, result.backedUpCount)
        assertTrue(settings.lastBackupTimestamp.value >= before)
        val receipt = BackupReceipts.all(context).single()
        assertEquals(BackupReceipts.State.VERIFIED, receipt.state)
        assertEquals(onDrive().single().length(), receipt.sizeBytes)
        assertTrue(context.cacheDir.listFiles()!!.none { it.name.endsWith(".zip") })
    }

    @Test
    fun `a failed copy leaves no empty file behind and is not a success`() = run {
        FakeDriveProvider.mode = FakeDriveProvider.Mode.WRITE_FAILS
        val result = cloud.performBackupNow()
        assertFalse(result.success)
        assertTrue(onDrive().isEmpty())
        assertEquals(0L, settings.lastBackupTimestamp.value)
        assertTrue("must be repeated later", settings.backupWanted())
        assertTrue(context.cacheDir.listFiles()!!.none { it.name.endsWith(".zip") })
    }

    @Test
    fun `data lost by Drive is reported and the empty file is removed at the next backup`() = run {
        FakeDriveProvider.mode = FakeDriveProvider.Mode.LOSES_DATA
        val result = cloud.performBackupNow()
        assertFalse("0 bytes on Drive used to be reported as a success", result.success)
        assertEquals(0L, settings.lastBackupTimestamp.value)
        val empty = onDrive().single().name

        FakeDriveProvider.mode = FakeDriveProvider.Mode.OK
        DriveBackupClient.giveUpAfterMs = 0
        Thread.sleep(1100) // names carry seconds
        assertTrue(cloud.performBackupNow().success)
        assertFalse(onDrive().any { it.name == empty })
        assertEquals(1, onDrive().size)
    }

    @Test
    fun `an unconfirmed copy is kept while offline and confirmed later`() = run {
        cloud.performBackupNow()
        val good = BackupReceipts.all(context).single()
        BackupReceipts.put(context, good.copy(state = BackupReceipts.State.UPLOADING))
        DriveBackupClient.giveUpAfterMs = 0

        FakeDriveProvider.mode = FakeDriveProvider.Mode.OFFLINE
        assertNull(DriveBackupClient.recheck(context, tree.toString()))
        assertEquals("never delete what cannot be read", 1, onDrive().size)

        FakeDriveProvider.mode = FakeDriveProvider.Mode.OK
        assertEquals(good.startedMs, DriveBackupClient.recheck(context, tree.toString()))
        assertEquals(BackupReceipts.State.VERIFIED, BackupReceipts.all(context).single().state)
    }

    @Test
    fun `nothing is stored twice but a log or bundle found nowhere else is kept`() = run {
        File(rawLogs, "raw_log_cccc3333.txt").writeText("killed before stop")
        val only = File(recordings.recordingsDir, "session_dddd4444").apply { mkdirs() }
        val csv = File(context.cacheDir, "dddd4444_transactions.csv").apply { writeText("x") }
        ZipExporter.createTripZip(File(only, "dddd4444_bundle.zip"), listOf(csv))
        assertTrue(cloud.performBackupNow().success)
        val names = ZipFile(onDrive().single()).use { z -> z.entries().asSequence().map { it.name }.toList() }
        assertFalse("aaaa1111_bundle.zip" in names)
        assertFalse("raw_log_aaaa1111.txt" in names)
        assertTrue("dddd4444_bundle.zip" in names)
        assertTrue("raw_log_cccc3333.txt" in names)
    }

    @Test
    fun `restore on an empty phone brings back every file and a second restore adds nothing`() = run {
        assertTrue(cloud.performBackupNow().success)
        val before = context.filesDir.walkTopDown().filter { it.isFile && "bbbb2222" in it.name || it.isFile && "aaaa1111" in it.name }
            .filterNot { it.name.endsWith("_bundle.zip") }.associate { it.name to it.readText() }
        assertEquals(14, before.size)
        recordings.recordingsDir.deleteRecursively(); rawLogs.deleteRecursively()

        val file = Uri.fromFile(onDrive().single())
        assertTrue(recordings.importZipFile(file).success)
        val after = context.filesDir.walkTopDown().filter { it.isFile }.associateBy { it.name }
        before.forEach { (name, text) -> assertEquals(name, text, after[name]?.readText()) }
        ZipFile(after.getValue("aaaa1111_bundle.zip")).use { assertNotNull(it.getEntry("aaaa1111_route.csv")) }

        val once = repo.samplesForTripPids("aaaa1111", listOf("0D")).size
        assertEquals(50, once)
        repo.insertTrip(repo.getTripById("aaaa1111")!!.copy(mergedIntoId = "bbbb2222", notes = "mine"))
        assertTrue(recordings.importZipFile(file).success)
        assertEquals(once, repo.samplesForTripPids("aaaa1111", listOf("0D")).size)
        assertEquals("bbbb2222", repo.getTripById("aaaa1111")!!.mergedIntoId)
        assertEquals("mine", repo.getTripById("aaaa1111")!!.notes)
    }

    @Test
    fun `check tells a good, an empty and a cut-off backup apart`() = run {
        assertTrue(cloud.performBackupNow().success)
        val good = onDrive().single()
        val ok = DriveBackupClient.checkBackup(context, Uri.fromFile(good))
        assertNull(ok.error); assertEquals(2, ok.trips)
        assertEquals(BackupReceipts.all(context).single().sha256, ok.sha256)
        val empty = File(drive, "empty.zip").apply { createNewFile() }
        assertNotNull(DriveBackupClient.checkBackup(context, Uri.fromFile(empty)).error)
        for (length in 1 until good.length().toInt() step 97) {
            val cut = File(drive, "cut.zip").apply { writeBytes(good.readBytes().copyOf(length)) }
            assertNotNull("cut at $length", DriveBackupClient.checkBackup(context, Uri.fromFile(cut)).error)
        }
    }

    @Test
    fun `another account unlinks the old account's folder, the same account does not`() {
        settings.setLastBackupTimestamp(1_800_000_000_000L)
        settings.connectGoogleAccount("first@example.com")
        assertEquals(tree.toString(), settings.driveTreeUri())
        settings.connectGoogleAccount("second@example.com")
        assertNull(settings.driveTreeUri())
        assertEquals(0L, settings.lastBackupTimestamp.value)
    }

    @Test
    fun `without a folder nothing claims to be backed up`() = run {
        settings.setDriveTreeUri(null)
        assertFalse(cloud.performBackupNow().success)
        assertEquals(0L, settings.lastBackupTimestamp.value)
    }

    @Test
    fun `the drive link and account of the old phone are not restored`() {
        listOf("drive_tree_uri", "google_account_email", "last_verified_backup_timestamp", "last_backup_timestamp").forEach {
            assertFalse(it, com.example.backup.AppDataSnapshot.isRestorable("obd_research_prefs", it))
        }
        assertTrue(com.example.backup.AppDataSnapshot.isRestorable("obd_research_prefs", "ride_log"))
    }
}
