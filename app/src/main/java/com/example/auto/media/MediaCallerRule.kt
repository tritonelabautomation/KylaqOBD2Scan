package com.example.auto.media

/**
 * Pure function to decide if a client is allowed to access the media browser service.
 * Accepted: own app and com.google.android.projection.gearhead.
 * Only if packageManager.getPackagesForUid(clientUid) contains that package.
 */
object MediaCallerRule {
    const val ANDROID_AUTO = "com.google.android.projection.gearhead"

    fun isAllowed(ownPackage: String, clientPackage: String, packagesOfUid: List<String>): Boolean =
        (clientPackage == ownPackage || clientPackage == ANDROID_AUTO) && clientPackage in packagesOfUid
}

object MediaText {
    fun tileTitle(tile: com.example.auto.media.CarTiles.Tile): String =
        if (tile.value == "--") "${tile.label}: --"
        else "${tile.label}: ${tile.value} ${tile.unit}".trim()
}
