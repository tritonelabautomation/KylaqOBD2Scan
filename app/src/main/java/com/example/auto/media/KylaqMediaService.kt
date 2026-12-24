// Adapted from Skoda-Kushaq-Connect (MIT, (c) 2026 Navyansh Kothari)
package com.example.auto.media

import android.media.browse.MediaBrowser.MediaItem
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.service.media.MediaBrowserService
import com.example.di.AppContainer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Android Auto for APK installs (Android Auto's "Unknown sources" setting only covers media apps).
 *
 * Shown as a browse screen, never as a player.
 */
class KylaqMediaService : MediaBrowserService() {

    private lateinit var session: MediaSession
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var tilesJob: Job? = null

    override fun onCreate() {
        super.onCreate()

        // Init AppContainer
        AppContainer.init(applicationContext)

        session = MediaSession(this, "KylaqMediaService")
        // No callback: play requests are ignored.
        session.setCallback(object : MediaSession.Callback() {})

        // No Play button
        session.setPlaybackState(
            PlaybackState.Builder()
                .setState(PlaybackState.STATE_STOPPED, 0, 0f)
                .setActions(0)
                .build()
        )

        setSessionToken(session.sessionToken)

        // Combine flows and notify children changed
        tilesJob = serviceScope.launch {
            var lastTiles = emptyList<CarTiles.Tile>()
            combine(
                AppContainer.bluetoothManager.connectionState,
                AppContainer.obdScheduler.liveNumericMap,
                AppContainer.obdScheduler.realtimeEconomy,
                AppContainer.obdScheduler.tripEconomy,
                AppContainer.recordingManager.isRecording
            ) { connState, numeric, economy, trip, recording ->
                CarTiles.Input(
                    connected = connState == com.example.bluetooth.ConnectionState.CONNECTED,
                    numeric = numeric,
                    economy = economy,
                    trip = trip,
                    recording = recording
                )
            }.sample(2000L)
                .collect { input ->
                    val tiles = CarTiles.build(input, AppContainer.settingsRepository.alertThresholds())

                    var changed = false
                    for (tile in tiles) {
                        val lastTile = lastTiles.find { it.id == tile.id }
                        if (lastTile == null || lastTile.key() != tile.key()) {
                            notifyChildrenChanged("tile:${tile.id}")
                            changed = true
                        }
                    }
                    if (changed) {
                        notifyChildrenChanged("dashboard")
                    }
                    lastTiles = tiles
                }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        session.release()
        super.onDestroy()
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot? {
        if (rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true) return null

        if (!MediaCallerRule.isAllowed(packageName, clientPackageName, packageManager.getPackagesForUid(clientUid)?.toList().orEmpty())) {
            return null
        }

        val extras = Bundle().apply {
            putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
            putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1) // LIST
            putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1) // LIST
        }
        return BrowserRoot("root", extras)
    }

    override fun onLoadChildren(parentId: String, result: Result<List<MediaItem>>) {
        if (parentId == "root") {
            val items = listOf(
                MediaItem(
                    android.media.MediaDescription.Builder()
                        .setMediaId("dashboard")
                        .setTitle("Dashboard")
                        .build(),
                    MediaItem.FLAG_BROWSABLE
                )
            )
            result.sendResult(items)
        } else if (parentId == "dashboard") {
            val tiles = currentTiles()
            val items = tiles.map { tile ->
                MediaItem(
                    android.media.MediaDescription.Builder()
                        .setMediaId("tile:${tile.id}")
                        .setTitle(MediaText.tileTitle(tile))
                        .setSubtitle(tile.caption)
                        .build(),
                    MediaItem.FLAG_BROWSABLE
                )
            }
            result.sendResult(items)
        } else if (parentId.startsWith("tile:")) {
            val tileId = parentId.removePrefix("tile:")
            val tiles = currentTiles()
            val tile = tiles.find { it.id == tileId }
            if (tile != null) {
                val items = tile.details.map { (label, value) ->
                    MediaItem(
                        android.media.MediaDescription.Builder()
                            .setMediaId("detail:$tileId:${label}")
                            .setTitle("$label: $value")
                            .build(),
                        MediaItem.FLAG_BROWSABLE // Changed to FLAG_BROWSABLE
                    )
                }
                result.sendResult(items)
            } else {
                result.sendResult(emptyList())
            }
        } else {
            result.sendResult(emptyList())
        }
    }

    private fun currentTiles(): List<CarTiles.Tile> {
        val input = CarTiles.Input(
            connected = AppContainer.bluetoothManager.connectionState.value == com.example.bluetooth.ConnectionState.CONNECTED,
            numeric = AppContainer.obdScheduler.liveNumericMap.value,
            economy = AppContainer.obdScheduler.realtimeEconomy.value,
            trip = AppContainer.obdScheduler.tripEconomy.value,
            recording = AppContainer.recordingManager.isRecording.value
        )
        return CarTiles.build(input, AppContainer.settingsRepository.alertThresholds())
    }
}
