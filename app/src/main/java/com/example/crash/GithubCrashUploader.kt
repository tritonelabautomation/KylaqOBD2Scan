package com.example.crash

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Uploads crash logs to GitHub as Issues with label `crash-auto`.
 * Works only if BuildConfig.CRASH_REPORT_TOKEN is present — a fine-grained PAT with
 * issues:write on this repo. Token is injected via env CRASH_REPORT_TOKEN at build time
 * (GitHub secret + .env locally). Empty token = no GitHub push, but local file + Drive backup remain.
 *
 * Creates an issue via POST /repos/{repo}/issues. This does not start an agent.
 * Credentials in an APK can be extracted; an externally hosted ingestion service would be safer.
 *
 * All network on Dispatchers.IO, best-effort, never crashes the app.
 */
object GithubCrashUploader {

    private const val TAG = "GithubCrashUploader"

    suspend fun uploadIfConfigured(context: Context, file: File, crashText: String): Boolean = withContext(Dispatchers.IO) {
        val token = BuildConfig.CRASH_REPORT_TOKEN.trim()
        if (token.isBlank()) {
            Log.i(TAG, "CRASH_REPORT_TOKEN blank — report remains pending")
            return@withContext false
        }
        val repo = BuildConfig.CRASH_REPORT_REPO.ifBlank { "tritonelabautomation/KylaqOBD2Scan" }
        return@withContext try {
            val issueOk = createIssue(token, repo, context, file, crashText)
            // The issue already carries the report. Do not dispatch the legacy ingest
            // workflow: it interpolates external crash text into scripts.
            issueOk
        } catch (e: Exception) {
            Log.e(TAG, "GitHub upload failed", e)
            false
        }
    }

    /** Creates one issue. Null when it was created, else the reason why not, in plain words. */
    suspend fun createIssueIfConfigured(title: String, body: String, labels: List<String>): String? = withContext(Dispatchers.IO) {
        val token = BuildConfig.CRASH_REPORT_TOKEN.trim()
        if (token.isBlank()) return@withContext "this app version has no GitHub key"
        val repo = BuildConfig.CRASH_REPORT_REPO.ifBlank { "tritonelabautomation/KylaqOBD2Scan" }
        try {
            refusal(postIssue(token, repo, title, body, labels))
        } catch (e: java.io.IOException) {
            "GitHub could not be reached (${e.javaClass.simpleName})"
        }
    }

    /** What an HTTP answer of GitHub means for the owner; null when the issue was created. */
    internal fun refusal(code: Int): String? = when (code) {
        in 200..299 -> null
        401 -> "GitHub refused the key (401): it has expired or was deleted"
        403 -> "GitHub refused (403): the key may not create issues, or too many requests"
        404 -> "GitHub refused (404): the key has no access to this repository"
        410 -> "GitHub refused (410): issues are switched off in this repository"
        else -> "GitHub answered with error $code"
    }

    private fun createIssue(token: String, repo: String, context: Context, file: File, crashText: String): Boolean =
        postIssue(
            token, repo, CrashReporter.buildIssueTitle(crashText), CrashReporter.buildIssueBody(context, file, crashText),
            listOf("crash-auto", "auto-reported", "bug")
        ) in 200..299

    /** Returns GitHub's HTTP status code. */
    private fun postIssue(token: String, repo: String, title: String, body: String, labels: List<String>): Int {
        val url = URL("https://api.github.com/repos/$repo/issues")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "KylaqOBD2Scan-CrashReporter")
            doOutput = true
            connectTimeout = 15000
            readTimeout = 15000
        }

        val json = JSONObject().apply {
            put("title", title.take(200))
            put("body", body.take(60000))
            put("labels", JSONArray(labels))
        }

        conn.outputStream.use { it.write(json.toString().toByteArray()) }
        val code = conn.responseCode
        val response = try {
            conn.inputStream.bufferedReader().readText().take(1000)
        } catch (_: Exception) {
            conn.errorStream?.bufferedReader()?.readText()?.take(1000) ?: ""
        }
        Log.i(TAG, "GitHub issue create $code: $response")
        return code
    }

    private fun dispatchCrashIngest(token: String, repo: String, file: File, crashText: String): Boolean {
        // Triggers .github/workflows/crash-ingest.yml via repository_dispatch
        val url = URL("https://api.github.com/repos/$repo/dispatches")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "KylaqOBD2Scan-CrashReporter")
            doOutput = true
            connectTimeout = 10000
            readTimeout = 10000
        }

        // Keep payload small — workflow will create file from this
        val payload = JSONObject().apply {
            put("event_type", "crash-report")
            put("client_payload", JSONObject().apply {
                put("file_name", file.name)
                put("crash_log", crashText.take(10000))
                put("app_version", com.example.BuildConfig.VERSION_NAME)
                put("timestamp", System.currentTimeMillis())
            })
        }

        conn.outputStream.use { it.write(payload.toString().toByteArray()) }
        val code = conn.responseCode
        Log.i(TAG, "GitHub dispatch $code")
        return code in 200..299
    }

    /**
     * Anonymous fallback: try to create anonymous gist (no token) with crash log.
     * GitHub still allows anonymous gist creation via POST /gists without auth (rate-limited).
     * Returns gist URL or null.
     */
    fun tryAnonymousGist(crashText: String): String? {
        return try {
            val url = URL("https://api.github.com/gists")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "KylaqOBD2Scan-CrashReporter")
                doOutput = true
                connectTimeout = 10000
                readTimeout = 10000
            }
            val json = JSONObject().apply {
                put("public", false)
                put("description", "KylaqOBD2Scan auto crash ${System.currentTimeMillis()}")
                put("files", JSONObject().apply {
                    put("crash.txt", JSONObject().apply {
                        put("content", crashText.take(8000))
                    })
                })
            }
            conn.outputStream.use { it.write(json.toString().toByteArray()) }
            if (conn.responseCode in 200..299) {
                val resp = conn.inputStream.bufferedReader().readText()
                JSONObject(resp).optString("html_url")
            } else null
        } catch (_: Exception) {
            null
        }
    }
}
