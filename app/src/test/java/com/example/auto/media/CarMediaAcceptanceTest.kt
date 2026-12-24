package com.example.auto.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Supervisor acceptance test for the Android Auto media entry. Must pass unchanged. */
class CarMediaAcceptanceTest {
    private fun file(path: String) =
        listOf(File(path), File("app/$path")).firstOrNull { it.exists() } ?: error("$path not found")

    private fun xml(path: String) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file(path)).documentElement

    private fun Element.all(tag: String) =
        getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as Element } }

    private val manifest = xml("src/main/AndroidManifest.xml")
    private val source = file("src/main/java/com/example/auto/media/KylaqMediaService.kt").readText()
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), "").lines().joinToString("\n") { it.substringBefore("//") }

    @Test fun mediaServiceIsRegisteredLikeTheReference() {
        val s = manifest.all("service").single { it.getAttribute("android:name") == ".auto.media.KylaqMediaService" }
        assertEquals("true", s.getAttribute("android:exported"))
        assertEquals("@string/app_name", s.getAttribute("android:label"))
        assertTrue(s.getAttribute("android:icon").isNotEmpty())
        assertEquals(
            listOf("android.media.browse.MediaBrowserService"), s.all("action").map { it.getAttribute("android:name") }
        )
    }

    @Test fun carDescriptorOffersMediaAndKeepsTemplate() {
        val names = xml("src/main/res/xml/automotive_app_desc.xml").all("uses").map { it.getAttribute("name") }
        assertEquals(setOf("media", "template"), names.toSet())
        val app = manifest.all("application").single()
        assertTrue(app.all("meta-data").any {
            it.parentNode == app && it.getAttribute("android:name") == "com.google.android.gms.car.application" &&
                it.getAttribute("android:resource") == "@xml/automotive_app_desc"
        })
    }

    @Test fun existingCarServiceIsStillThere() {
        val s = manifest.all("service").single { it.getAttribute("android:name") == ".auto.ObdCarAppService" }
        assertTrue(s.all("action").all { it.getAttribute("android:name") == "androidx.car.app.CarAppService" })
    }

    @Test fun serviceOnlyReads() {
        for (bad in listOf(
            "startService", "startForegroundService", "isActive = true", "setActive(true)", "FLAG_PLAYABLE",
            "ObdQuickConnect", ".connect(", "startPolling", "sendCommand", "startRecording", "stopRecording"
        )) assertFalse("KylaqMediaService must not use $bad", bad in source)
    }

    @Test fun serviceUsesTheOwnersLimitsAndTheCallerRule() {
        assertTrue("owner limits", "alertThresholds()" in source)
        assertTrue("caller rule", "MediaCallerRule" in source && "getPackagesForUid" in source)
        assertTrue("session token", "sessionToken" in source || "setSessionToken" in source)
        assertTrue("scope is cancelled", "cancel()" in source)
        assertTrue("session is released", "release()" in source)
    }
}
