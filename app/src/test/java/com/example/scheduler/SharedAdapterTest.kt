package com.example.scheduler

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.bluetooth.Elm327Parser
import com.example.bluetooth.ElmResponse
import com.example.bluetooth.ElmTransport
import com.example.bluetooth.RawLogListener
import com.example.data.RawLogManager
import com.example.data.RecordingManager
import com.example.data.SettingsRepository
import com.example.data.db.TripRepository
import com.example.model.CapabilityStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

/** Reading fault codes during a drive must not send a recording request to the wrong control unit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SharedAdapterTest {

    /** Notes for every request which address the adapter was set to. */
    private class Adapter : ElmTransport {
        val sent: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
        @Volatile private var header = "7DF"
        override val isConnected = true
        override val deviceAddress: String? = null
        override suspend fun connect() = true
        override suspend fun disconnect() {}
        override suspend fun initializeAdapter(initSequence: List<String>): List<Pair<String, ElmResponse>> = emptyList()
        override fun setRawLogListener(listener: RawLogListener?) {}
        override suspend fun sendCommand(command: String, timeoutMs: Long): ElmResponse {
            delay(1)
            val raw = if (command.startsWith("AT")) {
                if (command.startsWith("ATSH")) header = command.removePrefix("ATSH").trim()
                "OK\r>"
            } else {
                sent += header to command
                when (command) {
                    "010C" -> "7E804410C0F28\r>"
                    "03" -> "7E9024300\r>"
                    else -> "NO DATA\r>"
                }
            }
            return Elm327Parser.parse(raw, 1L)
        }
    }

    @Test fun `questions between two readings never mix up the address`() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val scheduler = ObdScheduler(
            RecordingManager(context, RawLogManager(File(context.filesDir, "raw_logs").apply { mkdirs() }), TripRepository(context)),
            SettingsRepository(context)
        )
        scheduler.capabilityManager.markPidValidated("7E8", "0C", CapabilityStatus.DIRECT_VALIDATED)
        val adapter = Adapter()
        val scope = CoroutineScope(Dispatchers.IO + Job())
        scheduler.startPolling(scope, adapter)
        repeat(150) {
            assertEquals(listOf("7E9024300"), scheduler.askEcu(adapter, "7E1", "7E9", "03", 1000L).lines)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(500)) // polling goes by this clock
            delay(10)
        }
        scheduler.stopPolling()
        scope.coroutineContext[Job]!!.cancel()

        val asked = adapter.sent.filter { it.second == "03" }
        val readings = adapter.sent.filter { it.second == "010C" }
        assertEquals(150, asked.size)
        assertTrue("engine requests were answered in between: ${readings.size}", readings.size >= 5)
        assertEquals(setOf("7E1"), asked.map { it.first }.toSet())
        assertTrue("wrong address: ${readings.map { it.first }.toSet()}", readings.all { it.first == "7E0" || it.first == "7DF" })
    }
}
