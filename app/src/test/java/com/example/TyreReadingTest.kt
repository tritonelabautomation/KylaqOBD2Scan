package com.example

import com.example.tyre.TyreReading
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TyreReadingTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val uuid = "ff".repeat(15) + "e0"

    @Test fun `pressure, temperature and id are read`() {
        assertEquals(TyreReading("f10a04", 33, 31), TyreReading.decode(hex("0215 $uuid f10a 0421 8d")))
        assertEquals("above 127 and below zero", TyreReading("000001", 200, -10), TyreReading.decode(hex("0215 $uuid 0000 01c8 64")))
        assertNull("no valid temperature", TyreReading.decode(hex("0215 $uuid f10a 0421 00"))!!.celsius)
    }

    @Test fun `other beacons and damaged frames are ignored`() {
        assertNull(TyreReading.decode(null))
        assertNull(TyreReading.decode(hex("0215 $uuid f10a 0421")))
        assertNull(TyreReading.decode(hex("0215 ${"ff".repeat(15)}e1 f10a 0421 8d")))
        assertNull(TyreReading.decode(hex("1005 $uuid f10a 0421 8d")))
    }

    @Test fun `Android may hand sensor broadcasts to this app`() {
        val m = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.isFile }.readText()
        val scan = Regex("<uses-permission[^>]*BLUETOOTH_SCAN[^>]*>").find(m)!!.value
        assertFalse("neverForLocation makes Android hide iBeacon frames", "neverForLocation" in scan)
    }
}
