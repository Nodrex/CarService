package com.nodrex.carservice.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID

class ObdManager(
    private val context: Context?,
    private val targetMacAddress: String? = null,
    private val namePrefixes: List<String> = DEFAULT_NAME_PREFIXES
) {

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val DEFAULT_NAME_PREFIXES: List<String> = listOf("OBD", "ELM327", "OBDLink")

        private const val CONNECTION_TIMEOUT_MS = 8_000L
        private const val FALLBACK_DELAY_MS = 700L
        private const val RETRY_ROUND_DELAY_MS = 1_000L
        private const val MAX_CONNECT_ROUNDS = 2
        private const val COMMAND_TIMEOUT_MS = 3_000L
        private const val RESET_DELAY_MS = 500L
        private const val POLL_INTERVAL_MS = 25L

        private val ATRV_REGEX = Regex("""(\d+\.\d+)\s*V?""", RegexOption.IGNORE_CASE)
        private val PID_0142_REGEX = Regex("""410?42([0-9A-F]{4})""", RegexOption.IGNORE_CASE)
        private val ISOTP_FRAME_REGEX = Regex("""^([0-9A-F]):(.*)$""")
    }

    internal data class DtcEvaluationOutcome(
        val allowedDtcs: List<String>,
        val blockingDtcs: List<String>,
        val evapCodesCleared: Boolean
    )

    /**
     * Connects to the paired ELM327 / OBDLink adapter, reads battery voltage,
     * scans stored (Mode 03) and pending (Mode 07) DTCs, clears ONLY if strictly
     * within [ALLOWED_AUTO_CLEAR_DTCS] (`P2404`, `P0440`, `P0457`) with zero other
     * blocking DTCs, and guarantees socket disconnection before returning.
     */
    suspend fun runDiagnosticCheck(
        overrideMacAddress: String? = targetMacAddress
    ): Result<ObdCheckResult> = runObdCheck(overrideMacAddress)

    @SuppressLint("MissingPermission")
    suspend fun runObdCheck(
        overrideMacAddress: String? = targetMacAddress
    ): Result<ObdCheckResult> = withContext(Dispatchers.IO) {
        val sessionStartTime = System.currentTimeMillis()
        var socket: BluetoothSocket? = null
        try {
            val appContext = context
                ?: return@withContext Result.failure(IllegalStateException("Context is required for Bluetooth OBD session"))

            val hasBtConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            } else true
            val hasBtScan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            } else true

            AppLogger.log(
                "ObdManager: === Starting OBD-II session (targetMac=${overrideMacAddress ?: "Auto-detect"}, " +
                    "prefixes=$namePrefixes, permConnect=$hasBtConnect, permScan=$hasBtScan) ==="
            )

            val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                ?: return@withContext Result.failure(
                    IllegalStateException("BluetoothManager system service unavailable").also {
                        AppLogger.log("ObdManager: ERROR - ${it.message}")
                    }
                )
            val adapter = bluetoothManager.adapter
                ?: return@withContext Result.failure(
                    IllegalStateException("BluetoothAdapter unavailable on this device").also {
                        AppLogger.log("ObdManager: ERROR - ${it.message}")
                    }
                )

            AppLogger.log("ObdManager: BluetoothAdapter state=${adapter.state}, isEnabled=${adapter.isEnabled}")
            if (!adapter.isEnabled) {
                AppLogger.log("ObdManager: ERROR - Bluetooth adapter is currently disabled")
                return@withContext Result.failure(IllegalStateException("Bluetooth is disabled"))
            }

            val device = findPairedObdDevice(adapter, overrideMacAddress)
                ?: return@withContext Result.failure(
                    IllegalStateException("No paired OBD-II adapter found matching MAC=${overrideMacAddress ?: "none"} or prefixes=$namePrefixes").also {
                        AppLogger.log("ObdManager: ERROR - ${it.message}")
                    }
                )

            val safeName = try {
                device.name ?: "Unnamed Device"
            } catch (e: SecurityException) {
                "Unknown (SecurityException: ${e.message})"
            }
            val deviceTypeLabel = try {
                when (device.type) {
                    BluetoothDevice.DEVICE_TYPE_CLASSIC -> "CLASSIC"
                    BluetoothDevice.DEVICE_TYPE_LE -> "BLE"
                    BluetoothDevice.DEVICE_TYPE_DUAL -> "DUAL"
                    else -> "UNKNOWN(${device.type})"
                }
            } catch (_: SecurityException) { "?" }
            val bondLabel = try {
                when (device.bondState) {
                    BluetoothDevice.BOND_BONDED -> "BONDED"
                    BluetoothDevice.BOND_BONDING -> "BONDING"
                    BluetoothDevice.BOND_NONE -> "NONE"
                    else -> "${device.bondState}"
                }
            } catch (_: SecurityException) { "?" }
            val uuidsSummary = try {
                device.uuids?.joinToString { it.uuid.toString() } ?: "none-cached"
            } catch (_: SecurityException) { "?" }
            AppLogger.log(
                "ObdManager: Matched paired OBD device '$safeName' [${device.address}] " +
                    "(type=$deviceTypeLabel, bond=$bondLabel, cachedUuids=[$uuidsSummary])"
            )

            // Always cancel discovery before socket connection if BLUETOOTH_SCAN is granted
            if (hasBtScan) {
                try {
                    val cancelled = adapter.cancelDiscovery()
                    AppLogger.log("ObdManager: cancelDiscovery() called before connect (result=$cancelled)")
                } catch (e: SecurityException) {
                    AppLogger.log("ObdManager: cancelDiscovery skipped (${e.message})")
                }
            } else {
                AppLogger.log("ObdManager: BLUETOOTH_SCAN not granted; skipping cancelDiscovery()")
            }

            val createdSocket = connectWith3StepFallback(device)
            socket = createdSocket

            val result = runSessionOnStreams(createdSocket.inputStream, createdSocket.outputStream)

            val totalElapsed = System.currentTimeMillis() - sessionStartTime
            AppLogger.log("ObdManager: === OBD-II session completed successfully in ${totalElapsed}ms ===")
            Result.success(result)
        } catch (e: CancellationException) {
            AppLogger.log("ObdManager: Session coroutine cancelled (${e.message})")
            throw e
        } catch (e: Throwable) {
            val totalElapsed = System.currentTimeMillis() - sessionStartTime
            val causeInfo = e.cause?.let { " | cause=${it::class.simpleName}: ${it.message}" } ?: ""
            AppLogger.log(
                "ObdManager: === OBD-II session FAILED after ${totalElapsed}ms [${e::class.simpleName}: ${e.message}$causeInfo] ==="
            )
            Result.failure(e)
        } finally {
            try {
                if (socket != null) {
                    socket.close()
                    AppLogger.log("ObdManager: Bluetooth RFCOMM socket closed cleanly")
                }
            } catch (closeError: Throwable) {
                AppLogger.log("ObdManager: Error while closing RFCOMM socket - ${closeError::class.simpleName}: ${closeError.message}")
            }
        }
    }

    /**
     * Executes the full ELM327 initialization, battery check, Mode 03/07 DTC scan, and
     * strict 3-code allowlist Mode 04 clear over the provided [inputStream] and [outputStream].
     */
    internal suspend fun runSessionOnStreams(
        inputStream: InputStream,
        outputStream: OutputStream
    ): ObdCheckResult {
        // Initialization Sequence
        AppLogger.log("ObdManager: Running ELM327 initialization sequence (ATZ, ATE0, ATL0, ATS0, ATSP0)...")
        initializeElm327(inputStream, outputStream)
        AppLogger.log("ObdManager: ELM327 initialization complete")

        // Battery Voltage Check
        AppLogger.log("ObdManager: Querying 12V battery voltage...")
        val voltage = readBatteryVoltage(inputStream, outputStream)
        val batteryStatus = voltage?.let { mapVoltageToBatteryStatus(it) }
        if (batteryStatus != null) {
            AppLogger.log(
                "ObdManager: Battery Health -> voltage=${String.format(Locale.US, "%.2fV", batteryStatus.voltage)}, " +
                    "estimatedPercent=${batteryStatus.estimatedPercent}%, " +
                    "isCharging=${batteryStatus.isCharging}, " +
                    "healthLevel=${batteryStatus.healthLevel}"
            )
        } else {
            AppLogger.log("ObdManager: WARNING - Could not parse battery voltage from ATRV or PID 0142")
        }

        // Stored (Mode 03) & Pending (Mode 07) DTC Scan & Strict 3-Code EVAP Allowlist Auto-Clear
        AppLogger.log("ObdManager: Scanning stored DTCs (Mode 03) and pending DTCs (Mode 07)...")
        val storedDtcs = readStoredDtcs(inputStream, outputStream)
        val pendingDtcs = readPendingDtcs(inputStream, outputStream)

        val evaluation = evaluateAndClearDtcs(
            storedDtcs = storedDtcs,
            pendingDtcs = pendingDtcs,
            sendClearCommand = { clearDtcs(inputStream, outputStream) }
        )

        return ObdCheckResult(
            batteryStatus = batteryStatus,
            allowedDtcs = evaluation.allowedDtcs,
            blockingDtcs = evaluation.blockingDtcs,
            evapCodesCleared = evaluation.evapCodesCleared
        )
    }

    /**
     * Pure, testable strict 3-code allowlist evaluation & Mode 04 gate.
     *
     * - Normalizes (`trim().uppercase(Locale.US)`) and deduplicates `storedDtcs + pendingDtcs`.
     * - Partitions into `allowedDtcs` (`in ALLOWED_AUTO_CLEAR_DTCS`) and `blockingDtcs`.
     * - ONLY invokes [sendClearCommand] (Mode `04`) when `allowedDtcs.isNotEmpty() && blockingDtcs.isEmpty()`.
     */
    internal suspend fun evaluateAndClearDtcs(
        storedDtcs: List<String>,
        pendingDtcs: List<String>,
        sendClearCommand: suspend () -> Boolean
    ): DtcEvaluationOutcome {
        val allDtcs = (storedDtcs + pendingDtcs)
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()

        val allowedDtcs = allDtcs.filter { it in ALLOWED_AUTO_CLEAR_DTCS }
        val blockingDtcs = allDtcs.filter { it !in ALLOWED_AUTO_CLEAR_DTCS }

        AppLogger.log(
            "ObdManager: DTC scan result -> total=${allDtcs.size} (stored=${storedDtcs.size}, pending=${pendingDtcs.size}), " +
                "all=${if (allDtcs.isEmpty()) "None" else allDtcs.joinToString()}, " +
                "allowed=${if (allowedDtcs.isEmpty()) "None" else allowedDtcs.joinToString()}, " +
                "blocking=${if (blockingDtcs.isEmpty()) "None" else blockingDtcs.joinToString()}"
        )

        var evapCodesCleared = false
        if (allowedDtcs.isNotEmpty() && blockingDtcs.isEmpty()) {
            AppLogger.log(
                "ObdManager: ONLY allowlisted EVAP DTC(s) $allowedDtcs detected (zero blocking codes) -> sending Mode 04 (04) to clear DTCs..."
            )
            evapCodesCleared = sendClearCommand()
            AppLogger.log("ObdManager: Mode 04 clear confirmation = $evapCodesCleared")
        } else if (blockingDtcs.isNotEmpty()) {
            AppLogger.log(
                "ObdManager: Blocking DTC(s) $blockingDtcs detected (allowed=$allowedDtcs) -> " +
                    "STRICT 3-CODE GATE: aborting Mode 04 clear and leaving all ECU codes intact"
            )
        }

        return DtcEvaluationOutcome(
            allowedDtcs = allowedDtcs,
            blockingDtcs = blockingDtcs,
            evapCodesCleared = evapCodesCleared
        )
    }

    /**
     * 3-step RFCOMM fallback connector with a 1-second full retry round:
     * 1. `createInsecureRfcommSocketToServiceRecord(SPP_UUID)` (primary for ELM327 v1.5 / DUAL adapters)
     * 2. `createRfcommSocketToServiceRecord(SPP_UUID)`
     * 3. Reflection fallback `createInsecureRfcommSocket(1)`
     *
     * Waits `700ms` between attempts after closing any failed socket.
     * If all 3 fail in Round 1, waits `1000ms` and retries the exact same 3 steps once more.
     */
    @SuppressLint("MissingPermission")
    private suspend fun connectWith3StepFallback(device: BluetoothDevice): BluetoothSocket {
        val failureReasons = mutableListOf<String>()

        val attempts: List<Pair<String, () -> BluetoothSocket>> = listOf(
            "Attempt 1 (Insecure SPP)" to {
                device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            },
            "Attempt 2 (Secure SPP)" to {
                device.createRfcommSocketToServiceRecord(SPP_UUID)
            },
            "Attempt 3 (Reflection channel 1)" to {
                runCatching {
                    device.javaClass
                        .getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
                        .invoke(device, 1) as BluetoothSocket
                }.getOrElse { throw IOException("Reflection createInsecureRfcommSocket(1) failed: ${it.message}", it) }
            }
        )

        for (round in 1..MAX_CONNECT_ROUNDS) {
            AppLogger.log("ObdManager: --- RFCOMM Connection Round $round/$MAX_CONNECT_ROUNDS for ${device.address} ---")

            for ((index, attemptPair) in attempts.withIndex()) {
                val (label, socketFactory) = attemptPair
                var candidateSocket: BluetoothSocket? = null
                val attemptStart = System.currentTimeMillis()
                try {
                    AppLogger.log("ObdManager: [Round $round] $label -> creating socket & connecting (timeout=${CONNECTION_TIMEOUT_MS}ms)...")
                    candidateSocket = socketFactory()
                    connectWithTimeout(candidateSocket, CONNECTION_TIMEOUT_MS)
                    val elapsed = System.currentTimeMillis() - attemptStart
                    AppLogger.log(
                        "ObdManager: [Round $round] $label SUCCEEDED for ${device.address} in ${elapsed}ms"
                    )
                    return candidateSocket
                } catch (e: CancellationException) {
                    closeQuietly(candidateSocket)
                    throw e
                } catch (e: Throwable) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    closeQuietly(candidateSocket)
                    val reason = "R$round/$label (${elapsed}ms): ${e::class.simpleName}: ${e.message}"
                    failureReasons.add(reason)
                    AppLogger.log("ObdManager: [Round $round] $label FAILED after ${elapsed}ms -> ${e::class.simpleName}: ${e.message}")

                    if (index < attempts.lastIndex) {
                        AppLogger.log("ObdManager: Waiting ${FALLBACK_DELAY_MS}ms before next RFCOMM fallback method...")
                        delay(FALLBACK_DELAY_MS)
                    }
                }
            }

            if (round < MAX_CONNECT_ROUNDS) {
                AppLogger.log(
                    "ObdManager: All 3 RFCOMM methods failed in Round $round -> waiting ${RETRY_ROUND_DELAY_MS}ms before retrying all 3 steps..."
                )
                delay(RETRY_ROUND_DELAY_MS)
            }
        }

        val summary = failureReasons.joinToString(" | ")
        AppLogger.log("ObdManager: All RFCOMM connection attempts failed across $MAX_CONNECT_ROUNDS rounds -> [$summary]")
        throw IOException("Failed to connect to OBD-II adapter ${device.address} after $MAX_CONNECT_ROUNDS rounds ($summary)")
    }

    private fun closeQuietly(socket: BluetoothSocket?) {
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    fun findPairedObdDevice(
        adapter: BluetoothAdapter,
        macAddress: String? = targetMacAddress
    ): BluetoothDevice? {
        val bondedDevices = try {
            adapter.bondedDevices ?: emptySet()
        } catch (e: SecurityException) {
            AppLogger.log("ObdManager: SecurityException reading bondedDevices - ${e.message}")
            return null
        }

        val bondedSummary = bondedDevices.joinToString { dev ->
            val n = try { dev.name } catch (_: SecurityException) { "?" }
            "'${n ?: "Unnamed"}'(${dev.address})"
        }
        AppLogger.log("ObdManager: Inspecting ${bondedDevices.size} paired device(s): [$bondedSummary]")

        if (!macAddress.isNullOrBlank()) {
            val matchByMac = bondedDevices.firstOrNull {
                it.address.equals(macAddress.trim(), ignoreCase = true)
            }
            if (matchByMac != null) {
                AppLogger.log("ObdManager: Exact MAC match found for $macAddress")
                return matchByMac
            } else {
                AppLogger.log("ObdManager: Configured MAC $macAddress not found in bonded devices; falling back to prefix match")
            }
        }

        return bondedDevices.firstOrNull { device ->
            val deviceName = try {
                device.name
            } catch (_: SecurityException) {
                null
            } ?: return@firstOrNull false

            namePrefixes.any { prefix ->
                deviceName.startsWith(prefix, ignoreCase = true) ||
                    deviceName.contains(prefix, ignoreCase = true)
            }
        }
    }

    private suspend fun connectWithTimeout(socket: BluetoothSocket, timeoutMs: Long) = withContext(Dispatchers.IO) {
        val watchdog = launch {
            delay(timeoutMs)
            AppLogger.log("ObdManager: Connection watchdog triggered after ${timeoutMs}ms; force-closing socket to unblock connect()")
            closeQuietly(socket)
        }
        try {
            socket.connect()
            if (!socket.isConnected) {
                throw IOException("Bluetooth RFCOMM socket failed to connect within ${timeoutMs}ms")
            }
        } catch (e: Throwable) {
            if (!watchdog.isActive) {
                throw IOException("Bluetooth connection timed out after ${timeoutMs}ms", e)
            }
            throw e
        } finally {
            watchdog.cancel()
        }
    }

    private suspend fun initializeElm327(
        inputStream: InputStream,
        outputStream: OutputStream
    ) {
        try {
            val atzResp = sendCommand(inputStream, outputStream, "ATZ")
            AppLogger.log("ObdManager: ATZ response -> '${atzResp.replace("\n", " | ")}'")
        } catch (e: Throwable) {
            AppLogger.log("ObdManager: ATZ warning (${e.message}) - continuing after ${RESET_DELAY_MS}ms reset delay")
        }
        delay(RESET_DELAY_MS)
        drainInputStream(inputStream)

        val initCommands = listOf("ATE0", "ATL0", "ATS0", "ATSP0")
        for (cmd in initCommands) {
            val resp = sendCommand(inputStream, outputStream, cmd)
            AppLogger.log("ObdManager: Init $cmd -> '${resp.replace("\n", " | ")}'")
        }
    }

    private suspend fun readBatteryVoltage(
        inputStream: InputStream,
        outputStream: OutputStream
    ): Float? {
        // 1. Primary: ATRV (reads pin 16 voltage directly, e.g. "12.5V")
        val atrvVoltage = try {
            val response = sendCommand(inputStream, outputStream, "ATRV")
            val parsed = parseAtrvVoltage(response)
            AppLogger.log("ObdManager: ATRV raw='${response.replace("\n", " | ")}' -> parsed=${parsed}V")
            parsed
        } catch (e: Throwable) {
            AppLogger.log("ObdManager: ATRV command failed (${e.message}); trying PID 0142 fallback...")
            null
        }

        if (atrvVoltage != null && atrvVoltage in 5.0f..20.0f) {
            return atrvVoltage
        }

        // 2. Fallback: OBD-II PID 0142 (Control Module Voltage: ((A * 256) + B) / 1000.0)
        return try {
            val response = sendCommand(inputStream, outputStream, "0142")
            val parsed = parsePid0142Voltage(response)
            AppLogger.log("ObdManager: PID 0142 raw='${response.replace("\n", " | ")}' -> parsed=${parsed}V")
            parsed
        } catch (e: Throwable) {
            AppLogger.log("ObdManager: PID 0142 fallback failed (${e.message})")
            null
        }
    }

    private suspend fun readStoredDtcs(
        inputStream: InputStream,
        outputStream: OutputStream
    ): List<String> {
        val response = sendCommand(inputStream, outputStream, "03")
        AppLogger.log("ObdManager: Mode 03 raw='${response.replace("\n", " | ")}'")
        return parseMode03Dtcs(response)
    }

    private suspend fun readPendingDtcs(
        inputStream: InputStream,
        outputStream: OutputStream
    ): List<String> {
        return try {
            val response = sendCommand(inputStream, outputStream, "07")
            AppLogger.log("ObdManager: Mode 07 raw='${response.replace("\n", " | ")}'")
            parseMode07Dtcs(response)
        } catch (e: Throwable) {
            AppLogger.log("ObdManager: Mode 07 pending DTC read failed (${e.message}); continuing with stored DTCs")
            emptyList()
        }
    }

    private suspend fun clearDtcs(
        inputStream: InputStream,
        outputStream: OutputStream
    ): Boolean {
        val response = sendCommand(inputStream, outputStream, "04")
        AppLogger.log("ObdManager: Mode 04 raw='${response.replace("\n", " | ")}'")
        return isMode04ClearConfirmed(response)
    }

    /**
     * Sends an AT or OBD command terminated by `\r` and reads the response until the `>` prompt
     * character is received, enforcing a 3-second read timeout per command.
     */
    private suspend fun sendCommand(
        inputStream: InputStream,
        outputStream: OutputStream,
        command: String,
        timeoutMs: Long = COMMAND_TIMEOUT_MS
    ): String = withContext(Dispatchers.IO) {
        val cmdStart = System.currentTimeMillis()
        drainInputStream(inputStream)

        AppLogger.log("ObdManager: TX >> '$command\\r'")
        val payload = "$command\r".toByteArray(StandardCharsets.US_ASCII)
        outputStream.write(payload)
        outputStream.flush()

        val buffer = StringBuilder()
        var totalBytesRead = 0
        try {
            withTimeout(timeoutMs) {
                while (isActive) {
                    val available = inputStream.available()
                    if (available > 0) {
                        val bytes = ByteArray(available.coerceAtMost(256))
                        val readCount = inputStream.read(bytes)
                        if (readCount == -1) {
                            throw IOException("Bluetooth stream closed (EOF) while reading response for '$command'")
                        }
                        totalBytesRead += readCount
                        for (i in 0 until readCount) {
                            val ch = bytes[i].toInt().toChar()
                            if (ch == '>') {
                                return@withTimeout
                            }
                            buffer.append(ch)
                        }
                    } else {
                        delay(POLL_INTERVAL_MS)
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            val elapsed = System.currentTimeMillis() - cmdStart
            val partial = buffer.toString().replace("\r", "\\r").replace("\n", "\\n")
            AppLogger.log("ObdManager: RX TIMEOUT (${elapsed}ms/${timeoutMs}ms, bytes=$totalBytesRead) on '$command', partial='$partial'")
            throw IOException("Timed out waiting for '>' prompt on command '$command' (partial: '$partial')", e)
        }

        val elapsed = System.currentTimeMillis() - cmdStart
        val rawEscaped = buffer.toString().replace("\r", "\\r").replace("\n", "\\n")
        val cleaned = cleanElmResponse(buffer.toString(), command)
        AppLogger.log("ObdManager: RX << '${cleaned.replace("\n", " | ")}' (${elapsed}ms, bytes=$totalBytesRead, raw='$rawEscaped')")
        cleaned
    }

    private fun drainInputStream(inputStream: InputStream) {
        try {
            while (inputStream.available() > 0) {
                val skipBytes = ByteArray(inputStream.available().coerceAtMost(256))
                if (inputStream.read(skipBytes) <= 0) break
            }
        } catch (_: IOException) {
        }
    }

    private fun cleanElmResponse(raw: String, command: String): String {
        return raw
            .replace("\r", "\n")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { it.equals(command, ignoreCase = true) }
            .filterNot { it.equals("SEARCHING...", ignoreCase = true) }
            .joinToString("\n")
    }

    internal fun parseAtrvVoltage(response: String): Float? {
        val match = ATRV_REGEX.find(response) ?: return null
        return match.groupValues[1].toFloatOrNull()
    }

    internal fun parsePid0142Voltage(response: String): Float? {
        val compactHex = response.uppercase(Locale.US).replace(Regex("[^0-9A-F]"), "")
        val match = PID_0142_REGEX.find(compactHex) ?: return null
        val abHex = match.groupValues[1]
        val a = abHex.substring(0, 2).toIntOrNull(16) ?: return null
        val b = abHex.substring(2, 4).toIntOrNull(16) ?: return null
        return ((a * 256) + b) / 1000.0f
    }

    internal fun parseMode03Dtcs(response: String): List<String> =
        parseDtcResponse(response, responseHeader = "43")

    internal fun parseMode07Dtcs(response: String): List<String> =
        parseDtcResponse(response, responseHeader = "47")

    /**
     * Parses a Mode 03 (`43`) or Mode 07 (`47`) response into normalized 5-character DTC strings
     * (e.g., `P2404`, `P0440`, `P0457`).
     *
     * Supports:
     * - Multi-ECU pipe- or newline-separated responses (e.g. `43012404 | 4300`, `47012404 | 4700`).
     * - ISO-TP / CAN multi-frame prefixes (`0:43...`, `1:...`, `2:...`) with optional byte-count header (`00A`).
     * - Both CAN DTC count-byte framing (`43 01 24 04`) and raw 2-byte pairs (`43 24 04 00 00 00 00`).
     * - Strips whitespace, `NO DATA`, `SEARCHING...`, `>`, and error lines per segment.
     */
    internal fun parseDtcResponse(response: String, responseHeader: String): List<String> {
        val normalizedHeader = responseHeader.uppercase(Locale.US)
        val dtcs = linkedSetOf<String>()
        val decodedPairs = mutableListOf<String>()

        val rawSegments = response
            .replace(">", "\n")
            .replace("\r", "\n")
            .replace("|", "\n")
            .lineSequence()
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .filterNot { segment ->
                segment.contains("NO DATA") ||
                    segment.contains("SEARCHING") ||
                    segment.contains("UNABLE TO CONNECT") ||
                    segment.contains("BUS INIT") ||
                    segment.contains("STOPPED") ||
                    segment.contains("ERROR") ||
                    segment == "OK"
            }
            .toList()

        if (rawSegments.isEmpty()) {
            return emptyList()
        }

        // Accumulator for ISO-TP multi-frame messages (`0:43...`, `1:...`, `2:...`)
        var multiFrameHex: StringBuilder? = null
        var multiFrameExpectedCount: Int? = null

        fun flushMultiFrame() {
            val payload = multiFrameHex?.toString() ?: return
            decodeWordsFromHex(payload, maxWords = multiFrameExpectedCount, outDtcs = dtcs, outPairs = decodedPairs)
            multiFrameHex = null
            multiFrameExpectedCount = null
        }

        for (segment in rawSegments) {
            val compactNoSpaces = segment.replace(Regex("\\s+"), "")
            val isoTpMatch = ISOTP_FRAME_REGEX.matchEntire(compactNoSpaces)

            if (isoTpMatch != null) {
                val frameIndexHex = isoTpMatch.groupValues[1]
                val frameBodyHex = isoTpMatch.groupValues[2].replace(Regex("[^0-9A-F]"), "")

                if (frameIndexHex == "0") {
                    flushMultiFrame()
                    val headerIdx = frameBodyHex.indexOf(normalizedHeader)
                    if (headerIdx != -1) {
                        val afterHeader = frameBodyHex.substring(headerIdx + normalizedHeader.length)
                        if (afterHeader.length >= 2) {
                            val countByte = afterHeader.substring(0, 2).toIntOrNull(16)
                            multiFrameExpectedCount = countByte?.takeIf { it > 0 }
                            multiFrameHex = StringBuilder(afterHeader.substring(2))
                        }
                    }
                } else if (multiFrameHex != null) {
                    multiFrameHex?.append(frameBodyHex)
                }
                continue
            }

            // Standard single-frame segment (not an ISO-TP `X:` frame)
            val hexOnly = compactNoSpaces.replace(Regex("[^0-9A-F]"), "")
            if (hexOnly.isEmpty()) continue

            // Pure 3-hex-char CAN ISO-TP byte-length header line (e.g. "00A", "008")
            if (hexOnly.length <= 3 && !hexOnly.startsWith(normalizedHeader)) {
                flushMultiFrame()
                continue
            }

            // Flush any previous multi-frame message before processing a new ECU single frame
            flushMultiFrame()

            val headerIdx = hexOnly.indexOf(normalizedHeader)
            if (headerIdx == -1) continue

            val afterHeader = hexOnly.substring(headerIdx + normalizedHeader.length)
            if (afterHeader.length < 2) continue

            // In ISO 15765-4 CAN single-frame responses, `afterHeader` starts with a 1-byte DTC count
            // followed by N * 4 hex chars, so `afterHeader.length % 4 == 2` (e.g., `00` -> len 2, `012404` -> len 6).
            // In non-CAN protocols (KWP2000 / ISO 9141 / J1850), there is no count byte and `afterHeader.length % 4 == 0`.
            val (dtcPayload, maxCount) = if (afterHeader.length % 4 == 2) {
                val count = afterHeader.substring(0, 2).toIntOrNull(16) ?: 0
                if (count == 0) {
                    "" to 0
                } else {
                    afterHeader.substring(2) to count
                }
            } else {
                afterHeader to null
            }

            decodeWordsFromHex(dtcPayload, maxWords = maxCount, outDtcs = dtcs, outPairs = decodedPairs)
        }

        flushMultiFrame()

        AppLogger.log(
            "ObdManager: parseDtcResponse(hdr=$normalizedHeader) -> segments=$rawSegments, decoded=$decodedPairs"
        )

        return dtcs.toList()
    }

    private fun decodeWordsFromHex(
        hexPayload: String,
        maxWords: Int?,
        outDtcs: MutableSet<String>,
        outPairs: MutableList<String>
    ) {
        var i = 0
        var decodedCount = 0
        while (i + 4 <= hexPayload.length) {
            if (maxWords != null && decodedCount >= maxWords) break
            val word = hexPayload.substring(i, i + 4)
            if (word != "0000") {
                val decoded = decodeDtcWord(word)
                if (decoded != null) {
                    outDtcs.add(decoded)
                    outPairs.add("$word->$decoded")
                    decodedCount++
                } else {
                    outPairs.add("$word->INVALID")
                }
            }
            i += 4
        }
    }

    internal fun decodeDtcWord(fourHexChars: String): String? {
        if (fourHexChars.length != 4) return null
        val firstNibble = fourHexChars[0].digitToIntOrNull(16) ?: return null
        val secondChar = fourHexChars[1]
        val rest = fourHexChars.substring(2)

        if (!secondChar.isDigit() && secondChar !in 'A'..'F') return null
        if (rest.any { it.digitToIntOrNull(16) == null }) return null

        val prefix = when ((firstNibble shr 2) and 0x03) {
            0 -> 'P'
            1 -> 'C'
            2 -> 'B'
            3 -> 'U'
            else -> 'P'
        }
        val firstDigit = (firstNibble and 0x03).toString()
        return "$prefix$firstDigit$secondChar$rest"
    }

    internal fun isAllowedAutoClearDtc(dtc: String): Boolean {
        val normalized = dtc.trim().uppercase(Locale.US)
        return normalized in ALLOWED_AUTO_CLEAR_DTCS
    }

    internal fun isMode04ClearConfirmed(response: String): Boolean {
        val compact = response.uppercase(Locale.US).replace(Regex("[^0-9A-Z]"), "")
        return compact.contains("44") || compact.equals("OK", ignoreCase = true)
    }
}
