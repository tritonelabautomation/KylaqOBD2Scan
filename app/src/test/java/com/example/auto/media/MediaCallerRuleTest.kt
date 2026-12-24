package com.example.auto.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaCallerRuleTest {

    private val own = "com.example.auto"

    @Test fun ownAppIsAllowed() {
        assertTrue(MediaCallerRule.isAllowed(own, own, listOf(own)))
    }

    @Test fun androidAutoIsAllowed() {
        assertTrue(
            MediaCallerRule.isAllowed(
                own,
                MediaCallerRule.ANDROID_AUTO,
                listOf(MediaCallerRule.ANDROID_AUTO)
            )
        )
    }

    @Test fun androidAutoNameWithoutUidPackageIsRejected() {
        assertFalse(
            MediaCallerRule.isAllowed(own, MediaCallerRule.ANDROID_AUTO, listOf("some.other.package"))
        )
    }

    @Test fun unknownAppIsRejected() {
        assertFalse(MediaCallerRule.isAllowed(own, "some.unknown.app", listOf("some.unknown.app")))
    }

    @Test fun emptyPackageListIsRejected() {
        assertFalse(MediaCallerRule.isAllowed(own, own, emptyList()))
    }

    @Test fun tileTitleWithValue() {
        val tile = CarTiles.Tile("speed", "Speed", "50", "km/h", "Not available", CarTiles.Level.NORMAL, emptyList())
        assertTrue(MediaText.tileTitle(tile) == "Speed: 50 km/h")
    }

    @Test fun tileTitleWithoutValue() {
        val tile = CarTiles.Tile("speed", "Speed", "--", "km/h", "Not available", CarTiles.Level.UNKNOWN, emptyList())
        assertTrue(MediaText.tileTitle(tile) == "Speed: --")
    }
}
