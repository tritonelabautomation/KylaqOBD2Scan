package com.example.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.example.BuildConfig
import java.io.File

/**
 * Receives asynchronous status callbacks from [PackageInstaller.Session.commit].
 *
 * When a sideloaded app commits an install session, Android responds first with
 * [PackageInstaller.STATUS_PENDING_USER_ACTION] carrying the system confirmation `Intent`
 * in [Intent.EXTRA_INTENT] (which we launch immediately), and then with either
 * [PackageInstaller.STATUS_SUCCESS] or a specific `STATUS_FAILURE_*` + message.
 */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_INSTALL_STATUS) return

        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val rawMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val targetVersionCode = intent.getIntExtra(EXTRA_TARGET_VERSION_CODE, 0)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    UpdateInstallEvents.emit(UpdateInstallEvents.Event.PendingUserConfirmation(sessionId))
                    runCatching { context.startActivity(confirmIntent) }.onFailure { err ->
                        val report = UpdateInstallDiagnostic.describeFailure(
                            status = PackageInstaller.STATUS_FAILURE,
                            rawMessage = "Could not open Android confirmation dialog: ${err.message ?: err.javaClass.simpleName}",
                            installedVersionCode = BuildConfig.VERSION_CODE,
                            targetVersionCode = targetVersionCode
                        )
                        persistDiagnostic(context, report.userMessage)
                        UpdateInstallEvents.emit(UpdateInstallEvents.Event.Failed(sessionId, report))
                    }
                } else {
                    val report = UpdateInstallDiagnostic.describeFailure(
                        status = PackageInstaller.STATUS_FAILURE,
                        rawMessage = "Missing EXTRA_INTENT for STATUS_PENDING_USER_ACTION",
                        installedVersionCode = BuildConfig.VERSION_CODE,
                        targetVersionCode = targetVersionCode
                    )
                    persistDiagnostic(context, report.userMessage)
                    UpdateInstallEvents.emit(UpdateInstallEvents.Event.Failed(sessionId, report))
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                clearPersistedDiagnostic(context)
                runCatching {
                    File(context.filesDir, "updates").listFiles()?.forEach { f ->
                        if (f.name.endsWith(".apk") || f.name.endsWith(".part")) f.delete()
                    }
                }
                UpdateInstallEvents.emit(UpdateInstallEvents.Event.Succeeded(sessionId))
            }

            else -> {
                val usableBytes = runCatching { context.filesDir.usableSpace }.getOrNull()
                val report = UpdateInstallDiagnostic.describeFailure(
                    status = status,
                    rawMessage = rawMessage,
                    installedVersionCode = BuildConfig.VERSION_CODE,
                    targetVersionCode = targetVersionCode,
                    usableSpaceBytes = usableBytes
                )
                if (report.shouldDeleteStagedApk) {
                    runCatching {
                        File(context.filesDir, "updates").listFiles()?.forEach { f ->
                            if (f.name.endsWith(".apk") || f.name.endsWith(".part")) f.delete()
                        }
                    }
                }
                if (!report.isAbortedByUser) {
                    persistDiagnostic(context, report.userMessage)
                }
                UpdateInstallEvents.emit(UpdateInstallEvents.Event.Failed(sessionId, report))
            }
        }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.aistudio.obdlogger.kxmpzq.ACTION_UPDATE_INSTALL_STATUS"
        const val EXTRA_TARGET_VERSION_CODE = "extra_target_version_code"
        private const val PREFS_NAME = "app_update_diag"
        private const val KEY_LAST_ERROR = "last_install_error"
        private const val KEY_LAST_ERROR_VC = "last_install_error_vc"

        fun persistDiagnostic(context: Context, message: String) {
            runCatching {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_ERROR, message)
                    .putInt(KEY_LAST_ERROR_VC, BuildConfig.VERSION_CODE)
                    .apply()
            }
        }

        fun consumePersistedDiagnostic(context: Context): String? {
            return runCatching {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val vc = prefs.getInt(KEY_LAST_ERROR_VC, -1)
                val msg = prefs.getString(KEY_LAST_ERROR, null)
                if (msg != null && vc != BuildConfig.VERSION_CODE) {
                    // An update succeeded since this error was recorded; clear stale error.
                    clearPersistedDiagnostic(context)
                    null
                } else {
                    msg
                }
            }.getOrNull()
        }

        fun clearPersistedDiagnostic(context: Context) {
            runCatching {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_LAST_ERROR)
                    .remove(KEY_LAST_ERROR_VC)
                    .apply()
            }
        }
    }
}
