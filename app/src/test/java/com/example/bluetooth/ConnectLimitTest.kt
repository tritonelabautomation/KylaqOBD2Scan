package com.example.bluetooth

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Bluetooth connect call ignores coroutine timeouts; only closing the socket frees it. */
class ConnectLimitTest {

    @Test fun aStuckConnectIsFreedByClosingTheSocket() = runBlocking(Dispatchers.IO) {
        val closed = CountDownLatch(1)
        val start = System.nanoTime()
        val ok = connectWithLimit(300L, close = { closed.countDown() }) {
            if (closed.await(20, TimeUnit.SECONDS)) throw IOException("socket closed")
        }
        assertFalse(ok)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
    }

    @Test fun aNormalConnectIsNotClosed() = runBlocking(Dispatchers.IO) {
        var closed = false
        assertTrue(connectWithLimit(5_000L, close = { closed = true }) { })
        assertFalse(closed)
    }

    @Test fun aRefusedConnectKeepsItsOwnError() = runBlocking(Dispatchers.IO) {
        val e = runCatching { connectWithLimit(5_000L, close = {}) { throw IOException("busy") } }.exceptionOrNull()
        assertEquals("busy", e?.message)
    }
}
