package com.example.check

import android.content.Context
import com.example.BuildConfig
import com.example.crash.GithubCrashUploader
import com.example.data.RecordingManager
import com.example.data.SessionJsonReader
import com.example.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Runs [TripCheck] over the trips on this phone and keeps the results. A trip is checked again
 * only when its files change. Never works while a drive is recorded. Nothing is sent unless the
 * owner presses Send or switches automatic sending on.
 */
class TripCheckRunner(
    private val context: Context,
    private val recordings: RecordingManager,
    private val settings: SettingsRepository
) {
    data class State(val running: Boolean = false, val results: List<TripCheck.Result> = emptyList(), val unsent: Int = 0) {
        val doubled: List<String> get() = results.filter { r -> r.problems.any { it.startsWith(TripCheck.DOUBLED) } }.map { it.tripId }
        val withProblems: List<TripCheck.Result> get() = results.filter { it.problems.isNotEmpty() }
    }

    private val prefs = context.getSharedPreferences("trip_check", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val oneAtATime = Mutex()
    private var waiting: Job? = null
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Later, so that saving the trip and the app start come first. */
    @Synchronized
    fun requestCheck(delayMs: Long = 60_000L) {
        waiting?.cancel()
        waiting = scope.launch {
            delay(delayMs)
            this@TripCheckRunner.scope.launch {
                checkTrips()
                if (settings.tripCheckAutoSend.value) send()
            }
        }
    }

    suspend fun checkTrips() = oneAtATime.withLock {
        val known = load()
        val dirs = recordings.recordingsDir.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("session_") && !it.name.startsWith("session_manual_") }
        val now = LinkedHashMap<String, Entry>()
        publish(known, running = true)
        try {
            for (dir in dirs) {
                val id = dir.name.removePrefix("session_")
                val stored = recordings.tripRepository.sampleCountForTrip(id)
                val fingerprint = "$VERSION|$stored|" + dir.listFiles().orEmpty().sortedBy { it.name }
                    .joinToString("|") { "${it.name.removePrefix(id)}:${it.length()}" }
                val old = known[id]
                now[id] = if (old?.fingerprint == fingerprint || recordings.isRecording.value) {
                    old ?: continue
                } else {
                    val result = runCatching { TripCheck.check(dir, id, stored) }
                        .getOrElse { TripCheck.Result(id, listOf("check failed: ${it.javaClass.simpleName}"), emptyList()) }
                    Entry(fingerprint, result, sent = old != null && old.sent && old.result.problems == result.problems)
                }
            }
            save(now)
        } finally {
            publish(load(), running = false)
        }
    }

    /** Removes copies of readings from the database, trip files stay as they are. Returns the outcome in words. */
    suspend fun removeDoubledRows(): String {
        val lines = oneAtATime.withLock {
            var removed = 0
            var trips = 0
            val failed = mutableListOf<String>()
            for (id in _state.value.doubled) {
                if (recordings.isRecording.value) { failed += "stopped, a drive is being recorded"; break }
                val rows = SessionJsonReader.countTransactionRows(File(recordings.recordingsDir, "session_$id/${id}_transactions.csv"))
                try {
                    removed += recordings.tripRepository.removeRepeatedSamples(id, rows)
                    trips++
                } catch (e: IllegalStateException) {
                    failed += "$id unchanged: ${e.message}"
                }
            }
            listOf("$removed doubled rows removed from $trips trips.") + failed
        }
        checkTrips()
        return lines.joinToString("\n")
    }

    /** The exact text that [send] uploads, or null when there is nothing new. */
    fun report(): String? = buildReport(load().values.filter { it.isUnsent }.map { it.result })

    /** Sends all unsent problems as ONE GitHub issue. Null when sent, else the reason why not. */
    suspend fun send(): String? = oneAtATime.withLock {
        val entries = load()
        val unsent = entries.values.filter { it.isUnsent }
        val text = buildReport(unsent.map { it.result }) ?: return@withLock "there is nothing new to send"
        val failure = GithubCrashUploader.createIssueIfConfigured(
            "Trip check: ${unsent.size} trip(s) with problems", text, listOf("trip-check", "auto-reported")
        )
        if (failure == null) {
            save(entries.mapValues { (_, e) -> if (e.isUnsent) e.copy(sent = true) else e })
            publish(load(), running = false)
        }
        failure
    }

    private data class Entry(val fingerprint: String, val result: TripCheck.Result, val sent: Boolean) {
        val isUnsent: Boolean get() = !sent && result.problems.isNotEmpty()
    }

    private fun publish(entries: Map<String, Entry>, running: Boolean) {
        _state.value = State(running, entries.values.map { it.result }, entries.values.count { it.isUnsent })
    }

    private fun load(): Map<String, Entry> = runCatching {
        val root = JSONObject(prefs.getString("results", "{}")!!)
        root.keys().asSequence().associateWith { id ->
            val o = root.getJSONObject(id)
            Entry(o.getString("fp"), TripCheck.Result(id, strings(o.getJSONArray("problems")), strings(o.getJSONArray("facts"))), o.getBoolean("sent"))
        }
    }.getOrDefault(emptyMap())

    private fun save(entries: Map<String, Entry>) {
        val root = JSONObject()
        entries.forEach { (id, e) ->
            root.put(id, JSONObject().put("fp", e.fingerprint).put("sent", e.sent)
                .put("problems", JSONArray(e.result.problems)).put("facts", JSONArray(e.result.facts)))
        }
        prefs.edit().putString("results", root.toString()).apply()
    }

    private fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }

    companion object {
        /** Raise when the checks change, so that every trip is checked again. */
        private const val VERSION = 3

        fun buildReport(results: List<TripCheck.Result>): String? {
            if (results.isEmpty()) return null
            val rt = Runtime.getRuntime()
            val usedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576
            return buildString {
                appendLine("App ${BuildConfig.VERSION_NAME}, memory $usedMb of ${rt.maxMemory() / 1048576} MB")
                results.forEach { r ->
                    appendLine().appendLine("Trip ${r.tripId}")
                    r.problems.forEach { appendLine("- PROBLEM: $it") }
                    r.facts.forEach { appendLine("- $it") }
                }
            }
        }
    }
}
