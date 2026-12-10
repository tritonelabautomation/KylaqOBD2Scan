package com.example.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches and installs updates published on the project's rolling GitHub Release.
 *
 * Uses Android's official [PackageInstaller.Session] API instead of a deprecated
 * `Intent.ACTION_VIEW` + `FileProvider` URI:
 *  1. Our own process writes and `fsync`s the SHA-256-verified APK bytes directly into
 *     `system_server`'s install session before any OEM confirmation activity opens —
 *     eliminating ColorOS / OxygenOS cross-activity `FileProvider` URI permission loss
 *     and staged-file deletion races.
 *  2. [UpdateInstallReceiver] receives the exact Android `STATUS_*` code and
 *     `EXTRA_STATUS_MESSAGE` if an install is ever rejected (storage, Play Protect,
 *     signature conflict, etc.), surfacing actionable diagnostics instead of a bare
 *     "App not installed." dialog.
 */
class UpdateManager(private val context: Context) {

    class UpdateException(message: String) : Exception(message)

    val updatesDir: File
        get() = File(context.filesDir, "updates").apply { if (!exists()) mkdirs() }

    /**
     * Fetches and parses `latest.json`. Null means the check itself failed (offline,
     * GitHub unreachable, or a malformed/incomplete feed) — which the UI must not report
     * as "you are up to date", so the version comparison is left to the caller.
     */
    fun fetchFeed(): AppUpdateInfo? = AppUpdateFeed.parse(httpGet(BuildConfig.UPDATE_FEED_URL))

    /** versionCode of the build currently installed. */
    fun installedVersionCode(): Int = BuildConfig.VERSION_CODE

    /**
     * Downloads the APK to app-private storage, reporting progress, then verifies it.
     * Reuses an already-verified staged APK for the same `versionCode` without deleting
     * or re-downloading it, and cleans older builds *before* downloading to save ~75 MB
     * of internal flash headroom.
     */
    fun download(
        info: AppUpdateInfo,
        onProgress: (receivedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File {
        val target = File(updatesDir, "KylaqOBD2Scan-${info.versionCode}.apk")

        // Reuse an already-downloaded and SHA-256-verified APK instead of deleting it
        // out from under an active installer or wasting 75 MB of mobile data.
        if (target.exists() && target.length() > 0L) {
            val cachedHash = runCatching { AppUpdateFeed.sha256Hex(target.inputStream()) }.getOrNull()
            if (cachedHash != null && AppUpdateFeed.sha256Matches(info.sha256, cachedHash)) {
                pruneStaleDownloads(keepVersionCode = info.versionCode)
                onProgress(target.length(), target.length())
                return target
            }
            target.delete()
        }

        // Free any older staged APKs BEFORE starting the new download.
        pruneStaleDownloads(keepVersionCode = info.versionCode)

        val usableBytes = runCatching { updatesDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        if (info.sizeBytes > 0L && usableBytes < info.sizeBytes * 2L) {
            throw UpdateException(
                "Low internal storage (${AppUpdateFeed.humanSize(usableBytes)} free) — " +
                    "free up space before downloading this ${AppUpdateFeed.humanSize(info.sizeBytes)} update"
            )
        }

        val tempFile = File(updatesDir, "KylaqOBD2Scan-${info.versionCode}.apk.part")
        if (tempFile.exists()) tempFile.delete()

        val conn = openConnection(info.apkUrl)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw UpdateException("GitHub returned HTTP $code for the APK download")
            }
            val declared = if (conn.contentLengthLong > 0L) conn.contentLengthLong else info.sizeBytes
            var received = 0L
            conn.inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        received += read
                        onProgress(received, declared)
                    }
                    output.fd.sync()
                }
            }

            if (declared > 0L && received != declared) {
                tempFile.delete()
                throw UpdateException(
                    "Download was truncated (${AppUpdateFeed.humanSize(received)} of " +
                        "${AppUpdateFeed.humanSize(declared)})"
                )
            }
            if (received <= 0L) {
                tempFile.delete()
                throw UpdateException("Download was empty")
            }

            // Verify what actually landed on disk before promoting tempFile -> target.
            val actual = AppUpdateFeed.sha256Hex(tempFile.inputStream())
            if (!AppUpdateFeed.sha256Matches(info.sha256, actual)) {
                tempFile.delete()
                throw UpdateException(
                    "Checksum mismatch - the downloaded APK does not match the SHA-256 " +
                        "published with the release, so it was discarded"
                )
            }

            if (target.exists()) target.delete()
            if (!tempFile.renameTo(target)) {
                tempFile.copyTo(target, overwrite = true)
                tempFile.delete()
            }

            pruneStaleDownloads(keepVersionCode = info.versionCode)
            return target
        } catch (e: UpdateException) {
            if (tempFile.exists()) tempFile.delete()
            throw e
        } catch (e: Exception) {
            if (tempFile.exists()) tempFile.delete()
            throw UpdateException("Download failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Compares the signing certificate of the installed app with the one inside the
     * downloaded APK. Includes a `GET_SIGNATURES` fallback for Android versions where
     * `getPackageArchiveInfo(..., GET_SIGNING_CERTIFICATES)` leaves `signingInfo` null.
     */
    @Suppress("DEPRECATION")
    fun installedSignatureMatchesApk(apk: File): Boolean? {
        return try {
            val pm = context.packageManager
            val installed = extractFirstCertBytes(
                primary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching {
                        pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    }.getOrNull()
                } else null,
                fallback = {
                    runCatching {
                        pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                    }.getOrNull()
                }
            )
            val candidate = extractFirstCertBytes(
                primary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching {
                        pm.getPackageArchiveInfo(
                            apk.absolutePath,
                            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
                        )
                    }.getOrNull()
                } else null,
                fallback = {
                    runCatching {
                        pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
                    }.getOrNull()
                }
            )
            if (installed == null || candidate == null) null
            else java.security.MessageDigest.isEqual(installed, candidate)
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun extractFirstCertBytes(
        primary: PackageInfo?,
        fallback: () -> PackageInfo?
    ): ByteArray? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && primary != null) {
            val signing = primary.signingInfo
            if (signing != null) {
                val signers = if (signing.hasMultipleSigners()) {
                    signing.apkContentsSigners
                } else {
                    signing.signingCertificateHistory
                }
                val bytes = signers?.firstOrNull()?.toByteArray()
                if (bytes != null) return bytes
            }
            val legacyBytes = primary.signatures?.firstOrNull()?.toByteArray()
            if (legacyBytes != null) return legacyBytes
        }
        val fb = fallback() ?: return null
        return fb.signatures?.firstOrNull()?.toByteArray()
    }

    /** Android 8+ needs "install unknown apps" granted for this app before installing. */
    fun canRequestPackageInstalls(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {}
        }
    }

    /**
     * Stages the verified APK directly into Android's [PackageInstaller.Session] and commits
     * it. Call from an IO thread because streaming ~75 MB + `fsync` performs disk I/O.
     */
    fun install(apk: File, targetVersionCode: Int = 0) {
        if (!apk.exists() || apk.length() <= 0L) {
            throw UpdateException("Staged APK is missing — tap \"Download & install\" again.")
        }
        UpdateInstallReceiver.clearPersistedDiagnostic(context)
        UpdateInstallEvents.clear()

        val installer = context.packageManager.packageInstaller
        abandonStaleSessions(installer)

        val totalSize = apk.length()
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(totalSize)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
            }
        }

        var sessionId = -1
        var session: PackageInstaller.Session? = null
        try {
            sessionId = installer.createSession(params)
            session = installer.openSession(sessionId)
            apk.inputStream().use { input ->
                session.openWrite("base.apk", 0L, totalSize).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                    session.fsync(output)
                }
            }

            val callbackIntent = Intent(context, UpdateInstallReceiver::class.java).apply {
                action = UpdateInstallReceiver.ACTION_INSTALL_STATUS
                setPackage(context.packageName)
                putExtra(UpdateInstallReceiver.EXTRA_TARGET_VERSION_CODE, targetVersionCode)
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, piFlags)

            session.commit(pendingIntent.intentSender)
            session.close()
            session = null
        } catch (io: IOException) {
            runCatching { session?.close() }
            if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
            val usable = runCatching { updatesDir.usableSpace }.getOrNull()
            val report = UpdateInstallDiagnostic.describeFailure(
                status = PackageInstaller.STATUS_FAILURE_STORAGE,
                rawMessage = io.message ?: "IOException while staging APK session",
                installedVersionCode = BuildConfig.VERSION_CODE,
                targetVersionCode = targetVersionCode,
                usableSpaceBytes = usable
            )
            throw UpdateException(report.userMessage)
        } catch (e: Exception) {
            runCatching { session?.close() }
            if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
            throw UpdateException("Could not stage update session: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Alternate `FileProvider` `ACTION_VIEW` launcher kept as a manual fallback button on
     * Settings -> App update in case a custom OEM ROM blocks `PackageInstaller.Session`.
     */
    @Suppress("DEPRECATION")
    fun installViaLegacyViewIntent(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        context.startActivity(intent)
    }

    /**
     * Opens the direct GitHub Release `.apk` URL in the phone's browser so Android's
     * Downloads / Files installer can apply the update in place without touching app data.
     */
    fun openApkDownloadInBrowser(apkUrl: String = BuildConfig.UPDATE_APK_URL) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun abandonStaleSessions(installer: PackageInstaller) {
        runCatching {
            installer.mySessions.forEach { info ->
                if (!info.isActive) {
                    runCatching { installer.abandonSession(info.sessionId) }
                }
            }
        }
    }

    private fun openConnection(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "KylaqOBD2Scan/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.SDK_INT})")
            setRequestProperty("Accept", "*/*")
        }

    private fun httpGet(url: String): String? = try {
        val conn = openConnection(url)
        try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    } catch (_: Exception) {
        null
    }

    /** Keeps only the newest APK; the app-private dir must not accumulate 75 MB builds. */
    private fun pruneStaleDownloads(keepVersionCode: Int) {
        val keep = "KylaqOBD2Scan-$keepVersionCode.apk"
        updatesDir.listFiles()?.forEach { f ->
            if ((f.name.endsWith(".apk") || f.name.endsWith(".part")) && f.name != keep) {
                f.delete()
            }
        }
    }
}
