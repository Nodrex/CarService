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
    private val context: Context,
    private val targetMacAddress: String? = null,
    private val namePrefixes: List<String> = DEFAULT_NAME_PREFIXES
) {

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val DEFAULT_NAME_PREFIXES: List<String> = listOf("OBD", "ELM327", "OBDLink")

        private const val CONNECTION_TIMEOUT_MS = 8_000L
        private const val COMMAND_TIMEOUT_MS = 3_000L
        private const val RESET_DELAY_MS = 500L
        private const val POLL_INTERVAL_MS = 25L

        private val ATRV_REGEX = Regex("""(\d+\.\d+)\s*V?""", RegexOption.IGNORE_CASE)
        private val PID_0142_REGEX = Regex("""410?42([0-9A-F]{4})""", RegexOption.IGNORE_CASE)
        private val EVAP_DTC_RANGE = 440..457
    }

    /**
     * Connects to the paired ELM327 / OBDLink adapter, reads battery voltage,
     * scans for stored DTCs, clears EVAP DTCs (`P0440`..`P0457`) if detected,
     * and guarantees socket disconnection before returning.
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
            val hasBtConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            } else true
            val hasBtScan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            } else true

            AppLogger.log(
                "ObdManager: === Starting OBD-II session (targetMac=${overrideMacAddress ?: "Auto-detect"}, " +
                    "prefixes=$namePrefixes, permConnect=$hasBtConnect, permScan=$hasBtScan) ==="
            )

            val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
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

            try {
                if (adapter.isDiscovering) {
                    adapter.cancelDiscovery()
                    AppLogger.log("ObdManager: Cancelled active Bluetooth discovery")
                }
            } catch (e: SecurityException) {
                AppLogger.log("ObdManager: cancelDiscovery skipped (${e.message})")
            }

            AppLogger.log("ObdManager: Creating RFCOMM socket (UUID=$SPP_UUID) and connecting (timeout=${CONNECTION_TIMEOUT_MS}ms)...")
            val createdSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
            socket = createdSocket

            val connectStart = System.currentTimeMillis()
            connectWithTimeout(createdSocket, CONNECTION_TIMEOUT_MS)
            AppLogger.log("ObdManager: RFCOMM socket connected to ${device.address} in ${System.currentTimeMillis() - connectStart}ms")

            val inputStream = createdSocket.inputStream
            val outputStream = createdSocket.outputStream

            // 4. Initialization Sequence
            AppLogger.log("ObdManager: Running ELM327 initialization sequence (ATZ, ATE0, ATL0, ATS0, ATSP0)...")
            initializeElm327(inputStream, outputStream)
            AppLogger.log("ObdManager: ELM327 initialization complete")

            // 5. Battery Voltage Check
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

            // 6. Stored (Mode 03) & Pending (Mode 07) DTC Scan & Strict EVAP-Only Auto-Clear
            AppLogger.log("ObdManager: Scanning stored DTCs (Mode 03) and pending DTCs (Mode 07)...")
            val storedDtcs = readStoredDtcs(inputStream, outputStream)
            val pendingDtcs = readPendingDtcs(inputStream, outputStream)
            val detectedDtcs = (storedDtcs + pendingDtcs).distinct()
            val (evapDtcs, nonEvapDtcs) = detectedDtcs.partition { isEvapDtc(it) }
            AppLogger.log(
                "ObdManager: DTC scan result -> total=${detectedDtcs.size} (stored=${storedDtcs.size}, pending=${pendingDtcs.size}), " +
                    "all=${if (detectedDtcs.isEmpty()) "None" else detectedDtcs.joinToString()}, " +
                    "evap=${if (evapDtcs.isEmpty()) "None" else evapDtcs.joinToString()}, " +
                    "nonEvap=${if (nonEvapDtcs.isEmpty()) "None" else nonEvapDtcs.joinToString()}"
            )

            var evapCodesCleared = false
            if (evapDtcs.isNotEmpty() && nonEvapDtcs.isEmpty()) {
                AppLogger.log("ObdManager: Solely EVAP DTC(s) $evapDtcs detected (no non-EVAP faults) -> sending Mode 04 (04) to clear DTCs...")
                evapCodesCleared = clearDtcs(inputStream, outputStream)
                AppLogger.log("ObdManager: Mode 04 clear confirmation = $evapCodesCleared")
            } else if (nonEvapDtcs.isNotEmpty()) {
                AppLogger.log(
                    "ObdManager: Non-EVAP DTC(s) $nonEvapDtcs detected -> STRICT GATE: aborting Mode 04 clear and leaving all ECU codes intact"
                )
            }

            val totalElapsed = System.currentTimeMillis() - sessionStartTime
            AppLogger.log("ObdManager: === OBD-II session completed successfully in ${totalElapsed}ms ===")

            Result.success(
                ObdCheckResult(
                    batteryStatus = batteryStatus,
                    evapDtcs = evapDtcs,
                    nonEvapDtcs = nonEvapDtcs,
                    evapCodesCleared = evapCodesCleared
                )
            )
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
            try {
                socket.close()
            } catch (_: Throwable) {
            }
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
     * Parses a Mode 03 (`43`) or Mode 07 (`47`) response into 5-character DTC strings
     * (e.g., `P0456`). Supports both single-frame (`430104560000`) and ISO 15765-4 CAN
     * multi-frame / spaces-off responses (`43 <count> <DTC1> <DTC2>...` or `43 <DTC1> <DTC2>...`).
     */
    internal fun parseDtcResponse(response: String, responseHeader: String): List<String> {
        if (response.contains("NO DATA", ignoreCase = true) ||
            response.contains("ERROR", ignoreCase = true) ||
            response.contains("UNABLE TO CONNECT", ignoreCase = true)
        ) {
            return emptyList()
        }

        val dtcs = linkedSetOf<String>()
        val lines = response
            .uppercase(Locale.US)
            .lineSequence()
            .map { it.replace(Regex("[^0-9A-F]"), "") }
            .filter { it.isNotEmpty() }
            .toList()

        val hexPayloadBuilder = StringBuilder()
        for (line in lines) {
            if (line.length <= 3 && !line.startsWith(responseHeader)) continue

            val headerIndex = line.indexOf(responseHeader)
            if (headerIndex != -1) {
                val afterHeader = line.substring(headerIndex + responseHeader.length)
                val dtcHex = if (afterHeader.length >= 2 && afterHeader.length % 4 == 2) {
                    afterHeader.substring(2)
                } else {
                    afterHeader
                }
                hexPayloadBuilder.append(dtcHex)
            } else if (line.length >= 3 && line[1] in '0'..'9' && line[0] in '0'..'2') {
                hexPayloadBuilder.append(line.substring(2))
            }
        }

        val payload = hexPayloadBuilder.toString()
        val decodedPairs = mutableListOf<String>()
        var i = 0
        while (i + 4 <= payload.length) {
            val word = payload.substring(i, i + 4)
            if (word != "0000") {
                val decoded = decodeDtcWord(word)
                if (decoded != null) {
                    dtcs.add(decoded)
                    decodedPairs.add("$word->$decoded")
                } else {
                    decodedPairs.add("$word->INVALID")
                }
            }
            i += 4
        }

        if (lines.isNotEmpty()) {
            AppLogger.log(
                "ObdManager: parseDtcResponse(hdr=$responseHeader) -> hexLines=$lines, " +
                    "payload='$payload', decoded=$decodedPairs"
            )
        }

        return dtcs.toList()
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

    internal fun isEvapDtc(dtc: String): Boolean {
        val normalized = dtc.trim().uppercase(Locale.US)
        if (!normalized.startsWith("P0") || normalized.length != 5) return false
        val codeNumber = normalized.substring(1).toIntOrNull() ?: return false
        return codeNumber in EVAP_DTC_RANGE
    }

    internal fun isMode04ClearConfirmed(response: String): Boolean {
        val compact = response.uppercase(Locale.US).replace(Regex("[^0-9A-Z]"), "")
        return compact.contains("44") || compact.equals("OK", ignoreCase = true)
    }
}
