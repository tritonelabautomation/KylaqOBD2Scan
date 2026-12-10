package com.example

import com.example.update.AppUpdateFeed
import com.example.update.UpdateInstallDiagnostic
import com.example.update.UpdateUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateInstallDiagnosticTest {

    private val sampleInfo = AppUpdateFeed.parse(
        """
        {
          "schema": 1,
          "versionCode": 10920,
          "versionName": "1.0.920",
          "apkUrl": "https://github.com/tritonelabautomation/KylaqOBD2Scan/releases/latest/download/KylaqOBD2Scan.apk",
          "sha256": "8a8026ac1275044f803a464c2509daa26a64701e12cef9aa98f39ebcaac50ead",
          "sizeBytes": 74969434
        }
        """.trimIndent()
    )!!

    @Test
    fun `signature conflict status flags signatureMismatch and preserves staged apk`() {
        val report = UpdateInstallDiagnostic.describeFailure(
            status = UpdateInstallDiagnostic.STATUS_FAILURE_CONFLICT,
            rawMessage = "INSTALL_FAILED_UPDATE_INCOMPATIBLE: Package signatures do not match",
            installedVersionCode = 10917,
            targetVersionCode = 10920
        )
        assertTrue(report.isSignatureConflict)
        assertFalse(report.isAbortedByUser)
        assertFalse(report.shouldDeleteStagedApk)
        assertTrue(report.userMessage.contains("Signature conflict"))
    }

    @Test
    fun `insufficient storage formats free space and keeps staged apk for retry`() {
        val report = UpdateInstallDiagnostic.describeFailure(
            status = UpdateInstallDiagnostic.STATUS_FAILURE_STORAGE,
            rawMessage = "INSTALL_FAILED_INSUFFICIENT_STORAGE",
            installedVersionCode = 10917,
            targetVersionCode = 10920,
            usableSpaceBytes = 420L * 1024L * 1024L
        )
        assertFalse(report.isSignatureConflict)
        assertFalse(report.shouldDeleteStagedApk)
        assertTrue(report.userMessage.contains("420.0 MB currently free"))
        assertTrue(report.userMessage.contains("1 GB"))
    }

    @Test
    fun `play protect or verification block advises pausing VPN or browser install`() {
        val report = UpdateInstallDiagnostic.describeFailure(
            status = UpdateInstallDiagnostic.STATUS_FAILURE_BLOCKED,
            rawMessage = "INSTALL_FAILED_VERIFICATION_FAILURE: Blocked by Play Protect",
            installedVersionCode = 10917,
            targetVersionCode = 10920
        )
        assertTrue(report.userMessage.contains("Play Protect"))
        assertTrue(report.userMessage.contains("VPN"))
    }

    @Test
    fun `corrupt or invalid apk marks staged file for deletion`() {
        val report = UpdateInstallDiagnostic.describeFailure(
            status = UpdateInstallDiagnostic.STATUS_FAILURE_INVALID,
            rawMessage = "INSTALL_PARSE_FAILED_NOT_APK",
            installedVersionCode = 10917,
            targetVersionCode = 10920
        )
        assertTrue(report.shouldDeleteStagedApk)
        assertFalse(report.isSignatureConflict)
    }

    @Test
    fun `version downgrade explains installed vs target versionCode`() {
        val report = UpdateInstallDiagnostic.describeFailure(
            status = UpdateInstallDiagnostic.STATUS_FAILURE_INVALID,
            rawMessage = "INSTALL_FAILED_VERSION_DOWNGRADE",
            installedVersionCode = 10925,
            targetVersionCode = 10920
        )
        assertTrue(report.shouldDeleteStagedApk)
        assertTrue(report.userMessage.contains("10925"))
        assertTrue(report.userMessage.contains("10920"))
    }

    @Test
    fun `user abort is marked non-destructive`() {
        val report = UpdateInstallDiagnostic.describeFailure(
            status = UpdateInstallDiagnostic.STATUS_FAILURE_ABORTED,
            rawMessage = "User aborted install",
            installedVersionCode = 10917,
            targetVersionCode = 10920
        )
        assertTrue(report.isAbortedByUser)
        assertFalse(report.shouldDeleteStagedApk)
        assertFalse(report.isSignatureConflict)
    }

    @Test
    fun `launch prompt never re-opens once download completes or session is installing`() {
        val fresh = UpdateUiState(available = sampleInfo)
        assertTrue(fresh.shouldPrompt)

        val downloading = fresh.copy(downloading = true)
        assertFalse(downloading.shouldPrompt)

        val staged = fresh.copy(stagedFile = File("/tmp/KylaqOBD2Scan-10920.apk"))
        assertFalse("must not re-pop behind PackageInstaller when stagedFile is present", staged.shouldPrompt)

        val installing = fresh.copy(installing = true)
        assertFalse(installing.shouldPrompt)

        val dismissed = fresh.copy(dismissed = true)
        assertFalse(dismissed.shouldPrompt)
    }
}
