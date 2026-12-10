package com.example.update

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure-JVM classifier and event bus for Android `PackageInstaller` session callbacks.
 *
 * Historically `UpdateManager` fired a deprecated `Intent.ACTION_VIEW` with a `FileProvider`
 * URI, which gives zero callback when the OEM installer fails (showing only a bare
 * "App not installed." dialog on ColorOS / OxygenOS / Play Protect / low-storage failures).
 * Streaming into `PackageInstaller.Session` both avoids cross-process `FileProvider` URI
 * permission loss AND delivers the exact OS `STATUS_*` code + `EXTRA_STATUS_MESSAGE` here.
 */
object UpdateInstallDiagnostic {

    // Mirrors android.content.pm.PackageInstaller.STATUS_* constants so unit tests run on pure JVM.
    const val STATUS_PENDING_USER_ACTION = -1
    const val STATUS_SUCCESS = 0
    const val STATUS_FAILURE = 1
    const val STATUS_FAILURE_BLOCKED = 2
    const val STATUS_FAILURE_ABORTED = 3
    const val STATUS_FAILURE_INVALID = 4
    const val STATUS_FAILURE_CONFLICT = 5
    const val STATUS_FAILURE_STORAGE = 6
    const val STATUS_FAILURE_INCOMPATIBLE = 7

    data class InstallFailureReport(
        val status: Int,
        val userMessage: String,
        val rawDetail: String,
        val isSignatureConflict: Boolean = false,
        val isAbortedByUser: Boolean = false,
        val shouldDeleteStagedApk: Boolean = false
    )

    fun describeFailure(
        status: Int,
        rawMessage: String?,
        installedVersionCode: Int,
        targetVersionCode: Int,
        usableSpaceBytes: Long? = null
    ): InstallFailureReport {
        val cleanRaw = rawMessage?.trim()?.takeIf { it.isNotEmpty() }
        val upper = cleanRaw?.uppercase().orEmpty()
        val rawDetail = cleanRaw ?: "PackageInstaller status=$status"

        if (status == STATUS_FAILURE_ABORTED || upper.contains("INSTALL_FAILED_ABORTED") || upper.contains("USER ABORTED")) {
            return InstallFailureReport(
                status = status,
                userMessage = "Install cancelled before completion. Tap \"Install now\" whenever you are ready.",
                rawDetail = rawDetail,
                isAbortedByUser = true
            )
        }

        if (
            status == STATUS_FAILURE_CONFLICT ||
            upper.contains("UPDATE_INCOMPATIBLE") ||
            upper.contains("INCONSISTENT_CERTIFICATES") ||
            upper.contains("SIGNATURES DO NOT MATCH")
        ) {
            return InstallFailureReport(
                status = status,
                userMessage = "Signature conflict ($rawDetail): the currently installed copy was signed " +
                    "with a different key than this release. Export a backup first (Settings → Drive Backup " +
                    "or Export ZIP), uninstall once, then install the new APK — all future updates will " +
                    "install in place.",
                rawDetail = rawDetail,
                isSignatureConflict = true
            )
        }

        if (status == STATUS_FAILURE_STORAGE || upper.contains("INSUFFICIENT_STORAGE")) {
            val freeLabel = usableSpaceBytes?.takeIf { it > 0L }?.let {
                " (${AppUpdateFeed.humanSize(it)} currently free)"
            }.orEmpty()
            return InstallFailureReport(
                status = status,
                userMessage = "Not enough free internal storage to install this update$freeLabel. " +
                    "Android needs roughly 1 GB of free internal space to stage and optimize a ~75 MB " +
                    "APK alongside the existing app. Free up storage, then tap \"Install now\".",
                rawDetail = rawDetail
            )
        }

        if (upper.contains("VERSION_DOWNGRADE")) {
            val targetLabel = if (targetVersionCode > 0) "build $targetVersionCode" else "this APK"
            return InstallFailureReport(
                status = status,
                userMessage = "Android refused a version downgrade: installed build $installedVersionCode " +
                    "is newer than $targetLabel ($rawDetail).",
                rawDetail = rawDetail,
                shouldDeleteStagedApk = true
            )
        }

        if (
            status == STATUS_FAILURE_BLOCKED ||
            upper.contains("VERIFICATION_FAILURE") ||
            upper.contains("VERIFICATION_TIMEOUT") ||
            upper.contains("USER_RESTRICTED") ||
            upper.contains("PLAY PROTECT") ||
            upper.contains("BLOCKED")
        ) {
            return InstallFailureReport(
                status = status,
                userMessage = "Install was blocked by Android / Play Protect or OEM security ($rawDetail). " +
                    "Check for any Play Protect \"More details → Install anyway\" prompt, pause active VPN / " +
                    "OEM Auto Blocker if enabled, or tap \"Download APK in Browser\" below.",
                rawDetail = rawDetail
            )
        }

        if (status == STATUS_FAILURE_INVALID || upper.contains("INSTALL_PARSE_FAILED") || upper.contains("INVALID_APK")) {
            return InstallFailureReport(
                status = status,
                userMessage = "Android reported an invalid or corrupted APK package ($rawDetail). " +
                    "The staged copy was cleared — tap \"Download & install\" to fetch a fresh copy, " +
                    "or use \"Download APK in Browser\".",
                rawDetail = rawDetail,
                shouldDeleteStagedApk = true
            )
        }

        if (status == STATUS_FAILURE_INCOMPATIBLE || upper.contains("OLDER_SDK") || upper.contains("NO_MATCHING_ABIS")) {
            return InstallFailureReport(
                status = status,
                userMessage = "Device compatibility check failed ($rawDetail).",
                rawDetail = rawDetail
            )
        }

        return InstallFailureReport(
            status = status,
            userMessage = "Android PackageInstaller could not complete the update ($rawDetail). " +
                "Tap \"Try alternate installer\" or \"Download APK in Browser\" below — both update " +
                "in place and keep all trips, fuel logs, and permissions.",
            rawDetail = rawDetail
        )
    }
}

/** Process-wide event stream connecting [UpdateInstallReceiver] to `MainViewModel`. */
object UpdateInstallEvents {

    sealed class Event {
        data class PendingUserConfirmation(val sessionId: Int) : Event()
        data class Succeeded(val sessionId: Int) : Event()
        data class Failed(
            val sessionId: Int,
            val report: UpdateInstallDiagnostic.InstallFailureReport
        ) : Event()
    }

    private val _events = MutableStateFlow<Event?>(null)
    val events: StateFlow<Event?> = _events.asStateFlow()

    fun emit(event: Event) {
        _events.value = event
    }

    fun clear() {
        _events.value = null
    }
}
