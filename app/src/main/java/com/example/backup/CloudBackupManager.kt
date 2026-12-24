package com.example.backup

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.example.data.RecordingManager
import com.example.data.SettingsRepository
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.UUID

data class BackupSyncResult(
    val success: Boolean,
    val backedUpCount: Int = 0,
    val restoredCount: Int = 0,
    val message: String = ""
)

data class CloudBackupInfo(
    val accountEmail: String?,
    val isAutoBackupEnabled: Boolean,
    val lastBackupFormatted: String,
    val pendingBackupsCount: Int
)

/**
 * The user dismissed the Google account chooser. Reported as a failure so callers get a
 * single `Result` type back, but callers should not show it as an error.
 */
class SignInCancelledException : Exception("Sign-in cancelled")

/**
 * Google Sign-In cannot run because no usable OAuth *Web application* client ID is
 * configured. The message tells the user exactly where to put one.
 */
class SignInNotConfiguredException(message: String) : Exception(message)

/**
 * Handles Google Drive cloud backup, Google identity sign-in via Credential Manager,
 * and background synchronization for OBD trip records and ZIP bundles.
 */
class CloudBackupManager(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val recordingManager: RecordingManager
) {
    private val credentialManager = CredentialManager.create(context)

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _syncStatusMessage = MutableStateFlow<String?>(null)
    val syncStatusMessage: StateFlow<String?> = _syncStatusMessage.asStateFlow()

    fun clearStatusMessage() {
        _syncStatusMessage.value = null
    }

    /**
     * Sets the sync status message. Thread-safe via MutableStateFlow.
     * Allows callers (e.g. UI events) to surface status updates without
     * needing direct access to the private MutableStateFlow.
     */
    fun setStatusMessage(message: String?) {
        _syncStatusMessage.value = message
    }

    /**
     * Resolves the OAuth *Web application* client ID for Google Sign-In.
     *
     * Precedence: value entered on-device (Settings → Cloud Backup) → `strings.xml` →
     * `BuildConfig.GOOGLE_WEB_CLIENT_ID`.
     *
     * FIX (sign-in never worked): the repository ships
     * `google_web_client_id = "YOUR_GOOGLE_WEB_CLIENT_ID.apps.googleusercontent.com"`. The old
     * code only checked `isNullOrBlank()`, so that placeholder was handed to Credential
     * Manager and Google Play services rejected the request (ApiException 10 /
     * DEVELOPER_ERROR) — the account chooser appeared and then nothing happened. Placeholders
     * are now detected and treated as "not configured", and a real client ID can be entered
     * in the app without rebuilding it.
     */
    fun readGoogleWebClientId(): String? {
        settingsRepository.googleWebClientId.value
            ?.takeIf { isUsableClientId(it) }
            ?.let { return it.trim() }

        val resId = context.resources.getIdentifier("google_web_client_id", "string", context.packageName)
        if (resId != 0) {
            context.getString(resId)?.takeIf { isUsableClientId(it) }?.let { return it.trim() }
        }

        return try {
            val field = com.example.BuildConfig::class.java.getField("GOOGLE_WEB_CLIENT_ID")
            (field.get(null) as? String)?.takeIf { isUsableClientId(it) }?.trim()
        } catch (_: Exception) {
            null
        }
    }

    /** True when Google Sign-In has everything it needs to run. */
    val isGoogleSignInConfigured: Boolean get() = readGoogleWebClientId() != null

    /**
     * Persists (or, when null/blank, clears) the on-device OAuth Web Client ID, so sign-in can
     * be configured without rebuilding the app.
     */
    fun setGoogleWebClientId(clientId: String?) {
        settingsRepository.setGoogleWebClientId(clientId?.trim()?.takeIf { it.isNotEmpty() })
    }

    /**
     * A client ID is usable only if it looks like a real OAuth Web client:
     * `<project>-<hash>.apps.googleusercontent.com`, and not one of the placeholders that
     * ship in the repo.
     */
    fun isUsableClientId(value: String?): Boolean {
        val candidate = value?.trim().orEmpty()
        if (candidate.isEmpty()) return false
        if (!candidate.endsWith(".apps.googleusercontent.com", ignoreCase = true)) return false
        if (PLACEHOLDER_CLIENT_ID.containsMatchIn(candidate)) return false
        // "<number>-<32 hex>.apps.googleusercontent.com" has at least 3 dots.
        return candidate.count { it == '.' } >= 3
    }

    /**
     * SHA-1 fingerprints of this build's signing certificate(s), colon separated — the exact
     * value that must be registered against the OAuth client in Google Cloud Console.
     * Works for the modern [android.content.pm.SigningInfo] API and the legacy path.
     */
    fun signingSha1Fingerprints(): List<String> {
        return try {
            val pm = context.packageManager
            val signatures = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                )
                val signing = info.signingInfo
                when {
                    signing == null -> emptyList()
                    signing.hasMultipleSigners() -> signing.apkContentsSigners?.toList() ?: emptyList()
                    else -> signing.signingCertificateHistory?.toList() ?: emptyList()
                }
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.GET_SIGNATURES
                ).signatures?.toList() ?: emptyList()
            }
            signatures.mapNotNull { signature ->
                try {
                    MessageDigest.getInstance("SHA-1").digest(signature.toByteArray())
                        .joinToString(":") { "%02X".format(it) }
                } catch (_: Exception) {
                    null
                }
            }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Turns a Credential Manager failure into something a person can act on. Google's own
     * message ("ApiException: 10") says nothing about the actual cause, which is nearly
     * always an OAuth client that does not list this package name + signing SHA-1.
     */
    private fun describeCredentialFailure(e: GetCredentialException): String {
        val raw = listOfNotNull(e.message, e.cause?.message, e.localizedMessage).joinToString(" ")
        val developerError = raw.contains("DEVELOPER_ERROR", ignoreCase = true) ||
            raw.contains("ApiException: 10") ||
            raw.contains("statusCode=10")
        val fingerprints = signingSha1Fingerprints().ifEmpty { listOf("unavailable") }
        return when {
            e is androidx.credentials.exceptions.NoCredentialException ->
                "No Google account could be offered to this app. Make sure you are signed in to " +
                    "a Google account on the phone, then register this build in Google Cloud Console: " +
                    "package ${context.packageName}, SHA-1 ${fingerprints.joinToString(" / ")}."
            developerError ->
                "Google rejected this app's OAuth client (DEVELOPER_ERROR). The Web Client ID must " +
                    "be type 'Web application', and its authorized Android client must list " +
                    "package ${context.packageName} with SHA-1 ${fingerprints.joinToString(" / ")}. " +
                    "After changing the console entry, force-stop Android Auto/Play services or " +
                    "reboot once — the mapping is cached."
            else ->
                "Sign-in failed (${e.type}): ${e.errorMessage ?: e.message ?: "unknown error"}. " +
                    "Package ${context.packageName}, SHA-1 ${fingerprints.joinToString(" / ")}."
        }
    }

    /**
     * Initiates Google Sign-In using AndroidX Credential Manager, then (when this build is
     * Firebase-configured) exchanges the ID token for a Firebase session.
     *
     * Failure modes are reported with actionable text — see [describeCredentialFailure].
     * A dismissed account chooser comes back as [SignInCancelledException], which callers
     * should not present as an error.
     */
    suspend fun signInWithGoogle(activity: android.app.Activity): Result<String> = withContext(Dispatchers.Main) {
        val serverClientId = readGoogleWebClientId()
        if (serverClientId == null) {
            return@withContext Result.failure(
                SignInNotConfiguredException(
                    "Google Sign-In needs an OAuth Web Client ID. Open Settings → Cloud Backup → " +
                        "\u201CGoogle Sign-In setup\u201D, paste the client ID from " +
                        "console.cloud.google.com (APIs & Services → Credentials → OAuth 2.0 Client " +
                        "IDs, type \u201CWeb application\u201D) and register this build\u2019s package name " +
                        "and SHA-1 shown there."
                )
            )
        }

        val rawNonce = UUID.randomUUID().toString()
        val hashedNonce = try {
            MessageDigest.getInstance("SHA-256").digest(rawNonce.toByteArray())
                .joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            rawNonce
        }

        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(false)
            .setServerClientId(serverClientId)
            .setAutoSelectEnabled(false)
            .setNonce(hashedNonce)
            .build()

        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()

        val response = try {
            credentialManager.getCredential(context = activity, request = request)
        } catch (cancelled: GetCredentialCancellationException) {
            return@withContext Result.failure(SignInCancelledException())
        } catch (noCredential: androidx.credentials.exceptions.NoCredentialException) {
            return@withContext Result.failure(Exception(describeCredentialFailure(noCredential)))
        } catch (credentialError: GetCredentialException) {
            // Rule 28: never fall back to a fake account on failure.
            return@withContext Result.failure(Exception(describeCredentialFailure(credentialError)))
        } catch (other: Exception) {
            return@withContext Result.failure(Exception("Sign-in error: ${other.message}"))
        }

        val credential = response.credential
        if (credential !is androidx.credentials.CustomCredential ||
            credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            return@withContext Result.failure(
                Exception("Unexpected credential type: ${credential::class.java.simpleName}")
            )
        }

        val googleId = try {
            GoogleIdTokenCredential.createFrom(credential.data)
        } catch (parseError: Exception) {
            return@withContext Result.failure(
                Exception("Could not read the Google ID token: ${parseError.message}")
            )
        }

        val email = googleId.id
        settingsRepository.connectGoogleAccount(email)
        settingsRepository.setGoogleAccountName(googleId.displayName ?: googleId.givenName)

        // Firebase is optional. A build without google-services.json has no FirebaseApp and
        // FirebaseAuth.getInstance() throws IllegalStateException; Google sign-in itself did
        // succeed, so say that instead of showing a confusing auth failure.
        val firebaseConfigured = try {
            com.google.firebase.FirebaseApp.getApps(context).isNotEmpty()
        } catch (_: Exception) {
            false
        }

        if (firebaseConfigured) {
            try {
                val firebaseCredential = GoogleAuthProvider.getCredential(googleId.idToken, null)
                FirebaseAuth.getInstance().signInWithCredential(firebaseCredential).await()
                _syncStatusMessage.value = "Signed in to Google & Firebase as $email"
            } catch (fbErr: Exception) {
                _syncStatusMessage.value = "Signed in to Google as $email, but Firebase auth failed: " +
                    (fbErr.localizedMessage ?: fbErr.message)
            }
        } else {
            _syncStatusMessage.value = "Signed in to Google as $email " +
                "(cloud sync limited: this build has no google-services.json, so Firebase is not configured)"
        }

        Result.success(email)
    }

    /**
     * Signs out of Google Credential Manager and clears account state.
     */
    suspend fun signOut() = withContext(Dispatchers.IO) {
        try {
            credentialManager.clearCredentialState(ClearCredentialStateRequest())
        } catch (_: Exception) {}
        settingsRepository.setGoogleAccountEmail(null)
        settingsRepository.setGoogleAccountName(null)
        settingsRepository.setAutoCloudBackup(false)
        _syncStatusMessage.value = "Signed out of Google Drive."
    }

    /**
     * Backups and restores run here, one at a time, and not in a screen's scope: leaving the
     * screen used to cancel the copy half way and leave an empty file on Drive.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val oneAtATime = Mutex()
    private var waiting: Job? = null

    /**
     * Automatic backup after a trip or an edit. Several requests close together become one
     * backup. While a drive is recorded nothing is uploaded; stopping it asks again.
     */
    @Synchronized
    fun requestBackup(delayMs: Long = REQUEST_DELAY_MS) {
        if (settingsRepository.driveTreeUri() == null) return
        settingsRepository.setBackupWanted(true)
        waiting?.cancel()
        waiting = scope.launch {
            delay(delayMs)
            // Own coroutine: a later request may cancel the waiting, never a running upload.
            this@CloudBackupManager.scope.launch {
                if (!settingsRepository.backupWanted() || recordingManager.isRecording.value) return@launch
                val result = runBackup(automatic = true) ?: return@launch
                if (!result.success || settingsRepository.backupShowNotification.value) {
                    notifySync(result.message, result.success)
                }
            }
        }
    }

    /** App start: settle uploads that were cut off, and repeat a backup that never succeeded. */
    fun onAppStart() {
        scope.launch {
            val tree = settingsRepository.driveTreeUri() ?: return@launch
            if (!DriveBackupClient.hasPersistedPermission(context, android.net.Uri.parse(tree))) {
                // Link copied from another phone, or access withdrawn: nothing here is backed up.
                settingsRepository.setLastBackupTimestamp(0L)
                return@launch
            }
            oneAtATime.withLock { settleEarlierUploads(tree) }
            // 0 = no backup was ever verified, e.g. right after the update that added the check.
            if (settingsRepository.backupWanted() || settingsRepository.lastBackupTimestamp.value == 0L) requestBackup()
        }
    }

    private suspend fun settleEarlierUploads(tree: String) {
        val confirmed = DriveBackupClient.recheck(context, tree) ?: return
        if (confirmed > settingsRepository.lastBackupTimestamp.value) settingsRepository.setLastBackupTimestamp(confirmed)
    }

    /** Full backup into the linked Drive folder, verified by reading it back. */
    suspend fun performBackupNow(): BackupSyncResult =
        scope.async { runBackup(automatic = false)!! }.await()

    /** @return null when an automatic backup is not useful (empty phone, folder already has backups). */
    private suspend fun runBackup(automatic: Boolean): BackupSyncResult? = oneAtATime.withLock {
        _isSyncing.value = true
        try {
            val tree = settingsRepository.driveTreeUri()
                ?: return@withLock finish(false, "Nothing was backed up: no Google Drive folder is linked. Pick a folder first.")
            val treeUri = android.net.Uri.parse(tree)
            settleEarlierUploads(tree)
            // A new phone before its restore: an empty backup would become the newest one.
            if (automatic && phoneHasNoTrips() && DriveBackupClient.listBackups(context, treeUri).isNotEmpty()) {
                settingsRepository.setBackupWanted(false)
                return@withLock null
            }
            if (automatic && !settingsRepository.backupWanted()) return@withLock null
            _syncStatusMessage.value = "Backing up to Google Drive..."
            val startedMs = System.currentTimeMillis()
            settingsRepository.setBackupWanted(false)
            val sent = try {
                DriveBackupClient.sendBackup(context, treeUri, recordingManager)
            } catch (e: Exception) {
                settingsRepository.setBackupWanted(true)
                return@withLock finish(false, "Backup failed: ${e.localizedMessage ?: e.message}. Nothing on the phone was changed.")
            }
            if (!sent.verified) {
                settingsRepository.setBackupWanted(true)
                return@withLock finish(
                    false,
                    "Backup ${sent.name} was sent, but Drive did not return the same data yet. It is NOT verified; the app checks it again later."
                )
            }
            // The folder may have been changed while this upload was running.
            if (settingsRepository.driveTreeUri() == tree) settingsRepository.setLastBackupTimestamp(startedMs)
            finish(
                true,
                "Backup verified: ${sent.trips} trip(s), ${sizeText(sent.sizeBytes)}, size and SHA-256 match (${sent.name}).",
                sent.trips
            )
        } finally {
            _isSyncing.value = false
        }
    }

    private fun finish(success: Boolean, message: String, trips: Int = 0): BackupSyncResult {
        _syncStatusMessage.value = message
        return BackupSyncResult(success = success, backedUpCount = trips, message = message)
    }

    fun phoneHasNoTrips(): Boolean =
        recordingManager.recordingsDir.listFiles().orEmpty().none { it.isDirectory && it.name.startsWith("session_") }

    /** Restores the newest backup that is not an empty file. */
    suspend fun restoreFromCloud(): BackupSyncResult {
        val tree = settingsRepository.driveTreeUri()
            ?: return finish(false, "No Google Drive folder is linked. Pick the folder that holds your backups.")
        val newest = withContext(Dispatchers.IO) {
            DriveBackupClient.listBackups(context, android.net.Uri.parse(tree)).firstOrNull { it.sizeBytes > 0 }
        } ?: return finish(false, "No usable backup was found in the linked Drive folder.")
        return restore(newest)
    }

    /** Restores one backup. Runs in the queue, so it never overlaps an upload. */
    suspend fun restore(file: DriveBackupClient.BackupFile): BackupSyncResult = scope.async {
        oneAtATime.withLock {
            _isSyncing.value = true
            _syncStatusMessage.value = "Restoring ${file.name}..."
            try {
                val res = recordingManager.importZipFile(file.uri)
                val msg = (if (res.success) "Restore finished: " else "Restore failed: ") + res.message
                _syncStatusMessage.value = msg
                BackupSyncResult(success = res.success, restoredCount = if (res.success) 1 else 0, message = msg)
            } catch (e: Exception) {
                finish(false, "Restore failed: ${e.localizedMessage ?: e.message}")
            } finally {
                _isSyncing.value = false
            }
        }
    }.await()

    /**
     * Triggers automatic background backup if enabled and user is logged in.
     */
    suspend fun performAutoBackupIfNeeded() {
        if (!settingsRepository.autoCloudBackup.value || settingsRepository.googleAccountEmail.value == null) return
        // Fuelio parity: Wi-Fi-only and once-daily gates for automatic syncs.
        if (settingsRepository.backupWifiOnly.value && !isOnWifi()) return
        if (settingsRepository.backupDaily.value) {
            val age = System.currentTimeMillis() - settingsRepository.lastBackupTimestamp.value
            if (age < 20L * 60 * 60 * 1000) return
        }
        val result = performBackupNow()
        if (settingsRepository.backupShowNotification.value) {
            notifySync(result.message, result.success)
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(net)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    /** Silent low-importance notification so owners see sync outcomes like Fuelio does. */
    private fun notifySync(message: String, success: Boolean) {
        val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_BACKUP) == null) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(CHANNEL_BACKUP, "Drive backup sync", android.app.NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = androidx.core.app.NotificationCompat.Builder(context, CHANNEL_BACKUP)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(if (success) "Drive backup complete" else "Drive backup problem")
            .setContentText(message)
            .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(message))
            .setSilent(true)
            .build()
        nm.notify(NOTIFICATION_BACKUP_ID, notification)
    }

    companion object {
        /**
         * The one button the owner asked for (2026-09-20, with a reference screenshot of another
         * app: "I asked for such a continue with google then choose which Google account I want
         * to login"). Wording is the Google-standard "Continue with Google"; once an account is
         * connected the same button becomes the way to SWITCH accounts, because tapping it signs
         * out first so the system sheet lists every Google account on the phone again instead of
         * silently reusing the stored one.
         */
        fun continueButtonLabel(signedInEmail: String?): String =
            if (signedInEmail.isNullOrBlank()) "Continue with Google" else "Switch Google account"

        /** Account type the system chooser lists: the Google accounts on the phone. */
        const val GOOGLE_ACCOUNT_TYPE = "com.google"

        /** Lets several edits in a row become one upload. */
        private const val REQUEST_DELAY_MS = 20_000L

        fun sizeText(bytes: Long): String =
            if (bytes < 1024 * 1024) "${bytes / 1024} KB"
            else String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)

        private const val CHANNEL_BACKUP = "backup_sync"
        private const val NOTIFICATION_BACKUP_ID = 9002

        /**
         * Values that ship in the repository as instructions-to-self. Sending any of these to
         * Google Play services produces ApiException 10 (DEVELOPER_ERROR), which reads like a
         * broken account chooser to the user.
         */
        private val PLACEHOLDER_CLIENT_ID = Regex(
            "(?i)^(your[_-]?|changeme|change[_-]?me|todo|tbd|xxx+|placeholder|dummy|example|test[_-]?)"
        )
    }
}
