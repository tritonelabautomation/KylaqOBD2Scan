package com.example.crash

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.example.BuildConfig
import com.example.data.CrashJournal
import com.example.data.CrashJournalPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Records are uploaded best-effort after a subsequent app start. An issue does not start an agent. */
object CrashReporter {

    private const val PREFS = "crash_reporter"
    private const val KEY_UPLOADED = "uploaded_set"
    private const val KEY_LAST_UPLOAD_MS = "last_upload_ms"
    private const val TAG = "CrashReporter"

    private val uploadMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun onAppStarted(context: Context) {
        val appCtx = context.applicationContext
        // Enrich Firebase Crashlytics with context if available (best-effort)
        runCatching { initCrashlyticsContext(appCtx) }

        // Auto-upload pending crashes without blocking UI
        scope.launch {
            runCatching { uploadPendingCrashes(appCtx) }
                .onFailure { Log.e(TAG, "uploadPending failed", it) }
        }
    }

    private fun initCrashlyticsContext(context: Context) {
        // Firebase Crashlytics is optional — if google-services.json missing or not initialized, this no-ops
        try {
            val crashlytics = com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance()
            crashlytics.setCustomKey("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            crashlytics.setCustomKey("android_sdk", Build.VERSION.SDK_INT)
            crashlytics.setCustomKey("android_release", Build.VERSION.RELEASE ?: "unknown")
            crashlytics.setCustomKey("app_version", BuildConfig.VERSION_NAME)
            crashlytics.setCustomKey("git_commit", BuildConfig.GIT_COMMIT)
            crashlytics.setCustomKey("build_number", BuildConfig.GITHUB_RUN_NUMBER)
            // Last session id if any
            val lastSession = context.filesDir.listFiles()?.firstOrNull { it.name == "recordings" }
            crashlytics.setCustomKey("has_recordings_dir", lastSession != null)
        } catch (_: Exception) {
            // Firebase not configured — fine
        }
    }

    suspend fun uploadPendingCrashes(context: Context, force: Boolean = false) = uploadMutex.withLock {
        // Respect opt-out (SettingsRepository default true)
        val enabled = context.getSharedPreferences("obd_research_prefs", Context.MODE_PRIVATE)
            .getBoolean("crash_reporting_enabled", true)
        if (!enabled && !force) return@withLock

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uploaded = prefs.getStringSet(KEY_UPLOADED, emptySet())?.toMutableSet() ?: mutableSetOf()
        val files = CrashJournal.crashFiles(context)
        if (files.isEmpty()) return@withLock

        // Throttle: at most once per 5 minutes to avoid spamming GitHub on boot loop (unless forced)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_UPLOAD_MS, 0L)
        if (!force && (now - last < 5 * 60 * 1000L && files.size == uploaded.size)) {
            // All already uploaded and recently checked
            return@withLock
        }

        var anyUploaded = false
        for (file in files) {
            if (file.name in uploaded) continue
            val text = runCatching { file.readText() }.getOrNull() ?: continue
            if (text.length < 20) continue

            // 1. Firebase Crashlytics log (anonymous, no token)
            runCatching {
                val c = com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance()
                c.log("Pending crash file: ${file.name}\n${text.take(8000)}")
                // Don't recordException here — this is a previous run's crash, not current
            }

            // 2. GitHub auto-issue if token present
            val githubOk = runCatching {
                GithubCrashUploader.uploadIfConfigured(context, file, text)
            }.getOrDefault(false)

            // Never label a failed or unconfigured upload successful. Save each success
            // immediately so interruption during a later upload does not resend earlier reports.
            if (githubOk) {
                uploaded.add(file.name)
                prefs.edit().putStringSet(KEY_UPLOADED, uploaded.toSet()).commit()
                anyUploaded = true
            }
            // Small delay between uploads to avoid rate limit
            kotlinx.coroutines.delay(2000L)
        }

        if (anyUploaded) {
            prefs.edit()
                .putStringSet(KEY_UPLOADED, uploaded)
                .putLong(KEY_LAST_UPLOAD_MS, now)
                .apply()
        }
    }

    fun buildIssueTitle(crashText: String): String {
        // First line of stacktrace or summarized
        val firstLine = crashText.lineSequence()
            .firstOrNull { it.contains("Exception") || it.contains("Error") }
            ?.trim()?.take(120) ?: "Unknown crash"
        return "Auto Crash: $firstLine"
    }

    fun buildIssueBody(context: Context, file: File, crashText: String): String {
        val version = CrashJournalPolicy.field(crashText, CrashJournalPolicy.APP_VERSION_KEY) ?: "unknown"
        val build = CrashJournalPolicy.field(crashText, CrashJournalPolicy.BUILD_KEY) ?: "unknown (legacy crash record)"
        val commit = CrashJournalPolicy.field(crashText, CrashJournalPolicy.COMMIT_KEY) ?: "unknown (legacy crash record)"
        val device = CrashJournalPolicy.field(crashText, CrashJournalPolicy.DEVICE_KEY) ?: "unknown"
        val ist = CrashJournalPolicy.crashedAt(crashText) ?: "unknown"
        // Truncate to GitHub issue body limit (65536) — keep 20k
        val truncated = crashText.take(20000)
        return """
            |**Auto-reported crash** — no user action (owner request 2026-09-23)
            |
            |**When (IST):** $ist
            |**File:** ${file.name}
            |**Crashed app:** $version (build $build) commit $commit
            |**Reporting app:** ${BuildConfig.VERSION_NAME} (build ${BuildConfig.GITHUB_RUN_NUMBER}) commit ${BuildConfig.GIT_COMMIT}
            |**Device:** $device
            |**Repo:** ${BuildConfig.CRASH_REPORT_REPO}
            |
            |**Stacktrace:**
            |``` 
            |$truncated
            |```
            |
            |**Context:**
            |- Crash logs dir: ${file.parent}
            |- Pending upload: auto via CrashReporter.onAppStarted()
            |- Local logs may also be included in backups if configured
            |- Label: crash-auto
            |
            |An issue alone does not start an automated coding agent.
            |Crash file also saved locally, never deleted (never-lose-logs).
        """.trimMargin()
    }

    fun pendingCount(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uploaded = prefs.getStringSet(KEY_UPLOADED, emptySet()) ?: emptySet()
        return CrashJournal.crashFiles(context).count { it.name !in uploaded }
    }
}
