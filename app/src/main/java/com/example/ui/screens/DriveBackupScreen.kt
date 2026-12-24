package com.example.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.backup.DriveBackupClient
import com.example.ui.theme.CyberCyan
import com.example.ui.theme.ElectricAmber
import com.example.ui.theme.NeonEmerald
import com.example.ui.theme.TextSecondaryDark
import com.example.ui.theme.WarningRed
import com.example.ui.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fuelio-style Google Drive backup that needs NO OAuth client: the system folder picker opens the
 * user's Drive (with the normal Google account chooser when signed out), we keep a persistable
 * permission, and backups flow as ZIP files both ways.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DriveBackupScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val settings = viewModel.settingsRepository
    val scope = rememberCoroutineScope()
    var treeUri by remember {
        mutableStateOf(
            runCatching {
                settings.driveTreeUri()?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            }.getOrNull()
        )
    }
    var status by remember { mutableStateOf<String?>(null) }
    val cloud = viewModel.cloudBackupManager
    val busy by cloud.isSyncing.collectAsState()
    var receipts by remember { mutableStateOf<Map<String, com.example.backup.BackupReceipts.Receipt>>(emptyMap()) }
    // Result of the Check button per backup: text and whether it is good.
    var checks by remember { mutableStateOf<Map<String, Pair<String, Boolean>>>(emptyMap()) }
    var checkingUri by remember { mutableStateOf<String?>(null) }
    var restoringName by remember { mutableStateOf<String?>(null) }
    var backups by remember { mutableStateOf<List<DriveBackupClient.BackupFile>>(emptyList()) }
    val autoBackup by settings.autoCloudBackup.collectAsState()
    val lastBackup by settings.lastBackupTimestamp.collectAsState()
    val showNotif by settings.backupShowNotification.collectAsState()
    val wifiOnly by settings.backupWifiOnly.collectAsState()
    val daily by settings.backupDaily.collectAsState()
    var pendingRestore by remember { mutableStateOf<DriveBackupClient.BackupFile?>(null) }
    val fuelRepo = viewModel.fuelLogRepository

    val csvExport = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            status = try {
                val csv = com.example.data.FuelLogCodec.toCsv(fuelRepo.entries())
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(csv.toByteArray()) }
                }
                "Fuel log CSV exported (${fuelRepo.entries().size} entries)."
            } catch (e: Exception) {
                "CSV export failed: ${e.message}"
            }
        }
    }

    val csvImport = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            status = try {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                }
                val incoming = com.example.data.FuelLogCodec.fromCsv(text)
                val merged = com.example.data.FuelLogCodec.merge(fuelRepo.entries(), incoming)
                fuelRepo.replaceAll(merged)
                "Merged ${incoming.size} CSV rows (${merged.size} total, duplicates skipped)."
            } catch (e: Exception) {
                "CSV import failed: ${e.message}"
            }
        }
    }

    fun refreshList() {
        val uri = treeUri ?: return
        scope.launch(Dispatchers.IO) {
            val hasPerm = DriveBackupClient.hasPersistedPermission(context, uri)
            if (!hasPerm) {
                withContext(Dispatchers.Main) {
                    backups = emptyList()
                    status = "Please re-select your Google Drive backup folder on this device to link permissions."
                }
                return@launch
            }
            val result = DriveBackupClient.listBackups(context, uri)
            val known = com.example.backup.BackupReceipts.all(context).associateBy { it.uri }
            withContext(Dispatchers.Main) {
                backups = result
                receipts = known
                // Only the hint above is outdated now; an error message must stay readable.
                if (status?.startsWith("Please re-select") == true) status = null
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val kept = runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }.isSuccess
            if (!kept) {
                status = "Backup failed: this folder does not give the app lasting access. Pick another one."
                return@rememberLauncherForActivityResult
            }
            val isNew = settings.driveTreeUri() != uri.toString()
            settings.linkDriveFolder(uri.toString())
            treeUri = uri
            status = when {
                cloud.phoneHasNoTrips() -> "Drive folder linked. This phone has no trips yet: use Restore below to bring them back."
                isNew -> "Drive folder linked. A full backup into it starts now."
                else -> "Drive folder linked. Backups will be written here."
            }
            refreshList()
            if (isNew) cloud.requestBackup(0L)
        }
    }

    LaunchedEffect(treeUri, busy) { refreshList() }
    val syncMessage by cloud.syncStatusMessage.collectAsState()
    LaunchedEffect(syncMessage) { syncMessage?.let { status = it } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Google Drive Backup", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = CyberCyan)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 12.dp)
        ) {
            item {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            "No OAuth setup needed",
                            color = NeonEmerald, fontSize = 13.sp, fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Unlike sign-in based sync, this uses Android's system folder picker: " +
                                "choose (or create) a folder inside your Google Drive. If Drive asks " +
                                "you to choose an account, that is Google's normal chooser. The app " +
                                "then keeps permission to that folder only - no cloud credentials " +
                                "are stored.",
                            color = TextSecondaryDark, fontSize = 11.sp
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { picker.launch(null) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (treeUri == null) "Choose folder on Google Drive" else "Change Drive folder")
                        }
                        if (treeUri == null) {
                            Text(
                                "No folder is linked: nothing is being backed up.",
                                color = WarningRed, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        } else {
                            settings.googleAccountEmail.collectAsState().value?.let {
                                Text(
                                    "The folder must be in the Drive of $it. The app cannot see which " +
                                        "account a folder belongs to, so check the account in the picker.",
                                    color = TextSecondaryDark, fontSize = 10.sp,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        status = "Sending backup and checking it…"
                                        scope.launch { status = cloud.performBackupNow().message }
                                    },
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f)
                                ) { Text("Send backup now") }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Auto-backup after every recording", color = TextSecondaryDark, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                Switch(checked = autoBackup, onCheckedChange = { settings.setAutoCloudBackup(it) })
                            }
                            Text(
                                "Last verified backup: " + (if (lastBackup > 0) {
                                    com.example.data.RecordTime.format("yyyy-MM-dd HH:mm:ss", lastBackup)
                                } else {
                                    "never"
                                }),
                                color = TextSecondaryDark, fontSize = 10.sp
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Show notification", color = TextSecondaryDark, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                Switch(checked = showNotif, onCheckedChange = { settings.setBackupShowNotification(it) })
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Daily backup service", color = TextSecondaryDark, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                Switch(checked = daily, onCheckedChange = { settings.setBackupDaily(it) })
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Auto sync only on Wi-Fi", color = TextSecondaryDark, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                Switch(checked = wifiOnly, onCheckedChange = { settings.setBackupWifiOnly(it) })
                            }
                        }
                    }
                }
            }
            item {
                Text("IMPORT/EXPORT SELECTIVELY", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Export writes fuel_log.csv to your Drive folder; import MERGES a CSV " +
                        "(duplicate fill-ups are skipped, existing entries win).",
                    color = TextSecondaryDark, fontSize = 11.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { csvExport.launch("fuel_log.csv") }, modifier = Modifier.weight(1f)) {
                        Text("Export CSV")
                    }
                    Button(onClick = { csvImport.launch(arrayOf("text/csv", "text/comma-separated-values")) }, modifier = Modifier.weight(1f)) {
                        Text("Import CSV (merge)")
                    }
                }
            }
            item {
                status?.let {
                    Text(
                        it,
                        color = if (it.startsWith("Backup failed") || it.contains("NOT verified") || it.startsWith("Nothing was backed up") || it.startsWith("Restore failed") || it.startsWith("Drive folder inaccessible")) WarningRed else ElectricAmber,
                        fontSize = 11.sp
                    )
                }
            }
            item {
                Text(
                    "BACKUPS IN THIS FOLDER (${backups.size})",
                    color = TextSecondaryDark, fontSize = 11.sp, fontWeight = FontWeight.Bold
                )
            }
            if (backups.isEmpty() && treeUri != null) {
                item { Text("No backup ZIPs found in this folder.", color = TextSecondaryDark, fontSize = 11.sp) }
            }
            itemsIndexed(backups, key = { index, file -> "${file.uri}_${file.name}_$index" }) { _, file ->
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(file.name, color = CyberCyan, fontSize = 12.sp)
                            Text(
                                "${com.example.backup.CloudBackupManager.sizeText(file.sizeBytes)} · ${java.util.Date(file.modifiedMs)}",
                                color = TextSecondaryDark, fontSize = 10.sp
                            )
                            val key = file.uri.toString()
                            val (text, good) = checks[key] ?: backupStateText(file.sizeBytes, receipts[key])
                            Text(
                                text,
                                color = if (good) NeonEmerald else if (file.sizeBytes == 0L || key in checks) WarningRed else ElectricAmber,
                                fontSize = 10.sp
                            )
                        }
                        TextButton(
                            onClick = {
                                val key = file.uri.toString()
                                checkingUri = key
                                scope.launch {
                                    val c = DriveBackupClient.checkBackup(context, file.uri)
                                    checks = checks + (key to backupCheckText(c, receipts[key]))
                                    checkingUri = null
                                }
                            },
                            enabled = checkingUri == null && restoringName == null && !busy
                        ) { Text(if (checkingUri == file.uri.toString()) "Checking…" else "Check") }
                        TextButton(
                            onClick = { pendingRestore = file },
                            enabled = restoringName == null && !busy && file.sizeBytes > 0
                        ) {
                            Text(if (restoringName == file.name) "Restoring…" else "Restore")
                        }
                    }
                }
            }
        }
    }

    pendingRestore?.let { file ->
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Files on Google Drive") },
            text = {
                Text(
                    "RESTORE replaces this phone's copies of the trips inside " + file.name +
                        " with the archive's copies, brings back its unsaved raw logs and applies"
                        + " its fuel / car-pool / settings snapshot. Trips NOT in the archive stay"
                        + " untouched. On THIS phone - where everything already matches the backup -"
                        + " the proof is the finished count line and the toast; on a fresh phone it"
                        + " rebuilds every trip. For a fuel-log-only merge use Import CSV instead."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = file
                        pendingRestore = null
                        restoringName = target.name
                        status = "Restoring " + target.name
                        scope.launch {
                            val outcome = cloud.restore(target).message
                            status = outcome
                            restoringName = null
                            Toast.makeText(context, outcome, Toast.LENGTH_LONG).show()
                        }
                    }
                ) { Text("RESTORE (OVERWRITE)") }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("CANCEL") } }
        )
    }
}

/** State of a listed backup before anyone pressed Check. Second value: proven good. */
internal fun backupStateText(sizeBytes: Long, receipt: com.example.backup.BackupReceipts.Receipt?): Pair<String, Boolean> = when {
    sizeBytes == 0L -> "EMPTY - this file holds no backup" to false
    receipt?.state == com.example.backup.BackupReceipts.State.VERIFIED && receipt.sizeBytes == sizeBytes ->
        "Verified · ${receipt.trips} trip(s) · size and SHA-256 match" to true
    receipt != null -> "NOT verified yet" to false
    else -> "Not checked - press Check" to false
}

/** Result of reading the whole backup from Drive. */
internal fun backupCheckText(
    check: DriveBackupClient.ZipCheck,
    receipt: com.example.backup.BackupReceipts.Receipt?
): Pair<String, Boolean> = when {
    check.error != null -> "NOT usable: ${check.error}" to false
    receipt != null && receipt.sha256 != check.sha256 -> "NOT the same as the backup this phone sent" to false
    else -> ("Good: ${check.trips} trip(s), everything readable" +
        if (receipt != null) ", SHA-256 matches" else "") to true
}
