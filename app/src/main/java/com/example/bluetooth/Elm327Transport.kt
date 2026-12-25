package com.example.bluetooth

import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import com.example.protocol.SafetyValidator
import com.example.protocol.ValidationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Listener for raw communication logging
 */
interface RawLogListener {
    fun onRawLog(
        timestampUtc: String,
        timestampMonotonic: Long,
        isTx: Boolean,
        canId: String?,
        rawText: String,
        status: String
    )
}

/**
 * Transport interface for communicating with ELM327 hardware or simulator
 */
interface ElmTransport {
    val isConnected: Boolean
    /** The Bluetooth device MAC address used for this connection, or null for simulation. */
    val deviceAddress: String?
    suspend fun connect(): Boolean
    suspend fun disconnect()
    /** Closes the link at once without waiting for a running command. */
    fun closeNow() {}
    suspend fun sendCommand(command: String, timeoutMs: Long = 1500L): ElmResponse
    suspend fun initializeAdapter(initSequence: List<String>): List<Pair<String, ElmResponse>>
    fun setRawLogListener(listener: RawLogListener?)
}

/**
 * Runs the blocking [connect] and calls [close] when it takes longer than [limitMs]; closing the socket
 * is the only way to free a stuck Bluetooth connect. False = the limit was reached.
 */
internal suspend fun connectWithLimit(limitMs: Long, close: () -> Unit, connect: () -> Unit): Boolean = coroutineScope {
    val limitReached = java.util.concurrent.atomic.AtomicBoolean(false)
    val guard = launch(Dispatchers.IO) {
        delay(limitMs)
        limitReached.set(true)
        runCatching(close)
    }
    try {
        connect()
    } catch (e: Exception) {
        if (!limitReached.get()) throw e
    } finally {
        guard.cancel()
    }
    !limitReached.get()
}

/**
 * Implementation of ElmTransport over Bluetooth Classic RFCOMM Socket
 */
class BluetoothElmTransport(
    private val socket: BluetoothSocket
) : ElmTransport {
    companion object {
        /** 15 seconds — long enough for a healthy RFCOMM handshake, short enough to avoid user-perceived freeze on a dead peer. */
        private const val CONNECT_TIMEOUT_MS = 15_000L
    }

    private val transportMutex = Mutex()

    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null
    private var rawLogListener: RawLogListener? = null

    @Volatile
    private var connected: Boolean = false

    /** Reason the most recent connect() attempt failed - lets BluetoothManager
     *  classify BUSY (another app holds the single RFCOMM channel) vs TIMEOUT. */
    @Volatile
    var lastConnectError: String? = null
        private set

    /** Captures the Bluetooth device MAC address at construction time so it can be
     *  stored in scan session records — fixing the regression where all sessions had
     *  adapterAddress = "00:00:00:00:00:00". */
    override val deviceAddress: String = socket.remoteDevice.address

    override val isConnected: Boolean
        get() = connected && socket.isConnected

    override fun setRawLogListener(listener: RawLogListener?) {
        this.rawLogListener = listener
    }

    override suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        lastConnectError = null
        try {
            if (!socket.isConnected) {
                // FIX P0-1: Bound RFCOMM connect() with a 15s timeout.
                // A stale or unresponsive peer (paired but out of range, half-open
                // socket, or zombie ELM327) can otherwise hang the call for ~30s
                // (Android BluetoothSocket default) or indefinitely, freezing the
                // entire transport layer and every dependent subsystem (scheduler,
                // discovery, dashboard). 15s is long enough for a healthy peer
                // (typical 1-3s) and short enough to surface the failure to the
                // user before they assume the app is dead.
                // The connect call ignores coroutine timeouts, so the limit closes the socket.
                if (!connectWithLimit(CONNECT_TIMEOUT_MS, close = { socket.close() }) { socket.connect() }) {
                    connected = false
                    lastConnectError = "Connection timeout after ${CONNECT_TIMEOUT_MS}ms (peer may be unreachable)"
                    logRaw(isTx = false, canId = null, text = "Connection timeout after ${CONNECT_TIMEOUT_MS}ms (peer may be unreachable)", status = "TIMEOUT")
                    return@withContext false
                }
            }
            inputStream = socket.inputStream
            outputStream = socket.outputStream
            connected = true
            true
        } catch (e: Exception) {
            connected = false
            lastConnectError = e.localizedMessage ?: e.javaClass.simpleName
            logRaw(isTx = false, canId = null, text = "Connection failed: ${e.localizedMessage}", status = "ERROR")
            false
        }
    }

    override fun closeNow() {
        connected = false
        runCatching { socket.close() }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        connected = false
        try {
            inputStream?.close()
        } catch (_: Exception) {}
        try {
            outputStream?.close()
        } catch (_: Exception) {}
        try {
            socket.close()
        } catch (_: Exception) {}
        logRaw(isTx = false, canId = null, text = "Bluetooth connection closed", status = "INFO")
    }

    override suspend fun sendCommand(command: String, timeoutMs: Long): ElmResponse = withContext(Dispatchers.IO) {
        transportMutex.withLock {
        // Enforce safety validator on all outgoing commands
        val validation = SafetyValidator.validateCommand(command)
        if (validation is ValidationResult.Rejected) {
            val err = "SAFETY BLOCKED: ${validation.reason}"
            logRaw(isTx = true, canId = null, text = "$command [BLOCKED]", status = "BLOCKED")
            return@withContext ElmResponse(
                rawText = "",
                lines = emptyList(),
                status = com.example.model.ResponseStatus.MALFORMED,
                isPromptReceived = false,
                durationMs = 0L,
                errorMessage = err
            )
        }

        val cleanCmd = command.trim()
        val startMonotonic = SystemClock.elapsedRealtime()
        logRaw(isTx = true, canId = null, text = cleanCmd, status = "TX")

        val out = outputStream
        val inStream = inputStream
        if (out == null || inStream == null || !isConnected) {
            return@withContext ElmResponse(
                rawText = "",
                lines = emptyList(),
                status = com.example.model.ResponseStatus.UNABLE_TO_CONNECT,
                isPromptReceived = false,
                durationMs = 0L,
                errorMessage = "Socket is not connected"
            )
        }

        try {
            // ELM327 BUFFER-LAG ROOT CAUSE (owner Kylaq discovery run 2026-09-16 08:57 IST,
            // re-confirmed by the exported JSON): the adapter can still be holding the PREVIOUS
            // command's frame when the next one is written, so answers land one command late -
            // TX 0100 returned a stale garbled frame, TX 0120 returned the 41 00 bitmap, TX 0180
            // returned the 41 A0 bitmap. Rejecting the PID mismatch was correct, but the cost was
            // real: the 0x00/0x20 blocks vanished (RPM, speed, coolant, MAP, timing, fuel rate),
            // PID 83/85/86 were never discovered, and a capability bitmap was decoded as "DPF
            // Temperature". Anything already sitting in the socket when we are about to transmit
            // is by definition an orphan - drop it so the next read belongs to this command.
            // Non-blocking, bounded, never waits for a response.
            var drainPasses = 0
            while (drainPasses < 8) {
                val pending = inStream.available()
                if (pending <= 0) break
                val skipped = inStream.read(ByteArray(minOf(pending, 512)))
                if (skipped <= 0) break
                drainPasses++
            }
            if (drainPasses > 0) {
                logRaw(isTx = false, canId = null, text = "[DRAINED $drainPasses stale RX chunk(s) before TX]", status = "LAG_GUARD")
            }

            // Write command with carriage return
            val cmdBytes = (cleanCmd + "\r").toByteArray(Charsets.US_ASCII)
            out.write(cmdBytes)
            out.flush()

            // Read until prompt '>' or timeout
            val buffer = StringBuilder()
            val byteBuffer = ByteArray(256)
            var promptFound = false

            while (isActive && SystemClock.elapsedRealtime() - startMonotonic < timeoutMs) {
                if (inStream.available() > 0) {
                    val bytesRead = inStream.read(byteBuffer)
                    if (bytesRead > 0) {
                        val chunk = String(byteBuffer, 0, bytesRead, Charsets.US_ASCII)
                        buffer.append(chunk)
                        if (chunk.contains(">")) {
                            promptFound = true
                            break
                        }
                    }
                } else {
                    kotlinx.coroutines.delay(10)
                }
            }

            val rawOutput = buffer.toString()
            val duration = SystemClock.elapsedRealtime() - startMonotonic
            val parsed = Elm327Parser.parse(rawOutput, duration)

            // Log RX lines
            if (parsed.lines.isNotEmpty()) {
                for (line in parsed.lines) {
                    logRaw(isTx = false, canId = null, text = line, status = parsed.status.name)
                }
            } else if (rawOutput.isNotBlank()) {
                logRaw(isTx = false, canId = null, text = rawOutput.trim(), status = parsed.status.name)
            } else {
                logRaw(isTx = false, canId = null, text = "[TIMEOUT / NO RX]", status = "TIMEOUT")
            }

            return@withContext parsed
        } catch (e: Exception) {
            val duration = SystemClock.elapsedRealtime() - startMonotonic
            logRaw(isTx = false, canId = null, text = "IO Error: ${e.localizedMessage}", status = "ERROR")
            return@withContext ElmResponse(
                rawText = "",
                lines = emptyList(),
                status = com.example.model.ResponseStatus.CAN_ERROR,
                isPromptReceived = false,
                durationMs = duration,
                errorMessage = e.localizedMessage
            )
        }
        }
    }

    override suspend fun initializeAdapter(initSequence: List<String>): List<Pair<String, ElmResponse>> {
        val results = mutableListOf<Pair<String, ElmResponse>>()
        for (cmd in initSequence) {
            val resp = sendCommand(cmd, timeoutMs = 2500L)
            results.add(Pair(cmd, resp))
            // Brief pause between init commands for ELM327 microcontrollers
            // FIX: Use delay() in coroutine context instead of Thread.sleep() which causes ANR
            kotlinx.coroutines.delay(100)
        }
        return results
    }

    private fun logRaw(isTx: Boolean, canId: String?, text: String, status: String) {
        // IST with offset (owner 2026-09-17: records use IST only, never UTC).
        val nowUtc = com.example.data.RecordTime.stamp()
        rawLogListener?.onRawLog(
            timestampUtc = nowUtc,
            timestampMonotonic = SystemClock.elapsedRealtime(),
            isTx = isTx,
            canId = canId,
            rawText = text,
            status = status
        )
    }
}
