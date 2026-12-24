package com.example.backup

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * What this phone knows about the backups it uploaded: the size and SHA-256 of the ZIP it built,
 * and whether the copy in the Drive folder was read back and matched.
 *
 * Kept in its own preferences file, which is not part of [AppDataSnapshot]: a receipt describes one
 * phone's uploads and must never arrive on another phone through a restore.
 */
object BackupReceipts {

    enum class State {
        /** File created on Drive, copy running. Found at start-up it means the app was killed. */
        UPLOADING,
        /** Copy finished, but reading it back did not (yet) return the same bytes. */
        UNCONFIRMED,
        /** Read back from the Drive folder: size and SHA-256 are the same as on the phone. */
        VERIFIED
    }

    data class Receipt(
        val uri: String,
        val treeUri: String,
        val name: String,
        val sizeBytes: Long,
        val sha256: String,
        val trips: Int,
        /** When the files were collected. Anything changed later is not in this backup. */
        val startedMs: Long,
        val state: State
    )

    private const val PREFS = "backup_receipts"
    private const val KEY = "receipts"
    private const val KEEP = 40

    @Synchronized
    fun all(context: Context): List<Receipt> = decode(prefs(context).getString(KEY, null))

    @Synchronized
    fun put(context: Context, receipt: Receipt) =
        save(context, all(context).filterNot { it.uri == receipt.uri } + receipt)

    @Synchronized
    fun remove(context: Context, uri: String) = save(context, all(context).filterNot { it.uri == uri })

    private fun save(context: Context, list: List<Receipt>) {
        // commit(): the record must be on disk before the upload starts, or a killed app leaves
        // an empty file on Drive that nobody remembers.
        prefs(context).edit()
            .putString(KEY, encode(list.sortedByDescending { it.startedMs }.take(KEEP)))
            .commit()
    }

    fun encode(list: List<Receipt>): String = JSONArray().apply {
        list.forEach { r ->
            put(
                JSONObject().put("uri", r.uri).put("tree", r.treeUri).put("name", r.name)
                    .put("size", r.sizeBytes).put("sha", r.sha256).put("trips", r.trips)
                    .put("started", r.startedMs).put("state", r.state.name)
            )
        }
    }.toString()

    fun decode(json: String?): List<Receipt> = runCatching {
        val a = JSONArray(json ?: return emptyList())
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Receipt(
                o.getString("uri"), o.getString("tree"), o.getString("name"), o.getLong("size"),
                o.getString("sha"), o.getInt("trips"), o.getLong("started"), State.valueOf(o.getString("state"))
            )
        }
    }.getOrDefault(emptyList())

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
