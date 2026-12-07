package com.example

import com.example.data.RawLogManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RawLogSnapshotTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun snapshotsCoalesceButEveryFrameIsFlushedAndFinalFrameAppears() = runTest {
        val manager = RawLogManager(tmp.root, 3, this)
        manager.startFileLogging("test")
        repeat(10) { manager.onRawLog("2026-12-03T12:00:00+05:30", 1L, false, null, "FRAME_$it", "OK") }
        val file = manager.currentLogFile!!
        assertEquals(10, file.readLines().count { it.contains("FRAME_") })
        assertTrue(manager.logs.value.isEmpty())
        runCurrent()
        advanceTimeBy(RawLogManager.SNAPSHOT_INTERVAL_MS)
        runCurrent()
        assertEquals(listOf("FRAME_7", "FRAME_8", "FRAME_9"), manager.logs.value.map { it.rawText })
        manager.stopFileLogging()
    }

    @Test fun clearCancelsPendingSnapshotAndNextFrameStillAppears() = runTest {
        val manager = RawLogManager(tmp.root, 3, this)
        manager.onRawLog("", 1L, false, null, "old", "OK")
        runCurrent()
        manager.clear()
        manager.onRawLog("", 2L, false, null, "new", "OK")
        runCurrent()
        advanceTimeBy(RawLogManager.SNAPSHOT_INTERVAL_MS)
        runCurrent()
        assertEquals(listOf("new"), manager.logs.value.map { it.rawText })
    }
}
