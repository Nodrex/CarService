package com.nodrex.carservice.obd

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/**
 * Strict 3-code EVAP allowlist. Mode 04 (Clear DTCs) is ONLY permitted when at least one
 * code from this set is detected AND zero codes outside this set exist.
 */
val ALLOWED_AUTO_CLEAR_DTCS: Set<String> = setOf("P2404", "P0440", "P0457")

enum class BatteryHealthLevel {
    HEALTHY_GREEN,
    WARNING_YELLOW,
    LOW_RED,
    CRITICAL_FLASHING_RED
}

data class BatteryStatus(
    val voltage: Float,
    val estimatedPercent: Int,
    val isCharging: Boolean,
    val healthLevel: BatteryHealthLevel
) {
    companion object {
        fun fromVoltage(voltage: Float): BatteryStatus = mapVoltageToBatteryStatus(voltage)
    }
}

data class ObdCheckResult(
    val batteryStatus: BatteryStatus?,
    val allowedDtcs: List<String>,
    val blockingDtcs: List<String>,
    val evapCodesCleared: Boolean
) {
    val allDtcs: List<String> get() = (allowedDtcs + blockingDtcs).distinct()
    val hasBlockingDtcs: Boolean get() = blockingDtcs.isNotEmpty()
}

/**
 * Shared observable state for OBD-II scans so the UI and CarAutomationService stay synchronized.
 */
object ObdStatusTracker {
    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _lastResult = MutableStateFlow<ObdCheckResult?>(null)
    val lastResult: StateFlow<ObdCheckResult?> = _lastResult.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun onScanStarted() {
        _isScanning.value = true
        _lastError.value = null
    }

    fun onScanSucceeded(result: ObdCheckResult) {
        _lastResult.value = result
        _lastError.value = null
        _isScanning.value = false
    }

    fun onScanFailed(errorMessage: String) {
        _lastError.value = errorMessage
        _isScanning.value = false
    }
}

/**
 * Pure mapping function for 12V lead-acid automotive battery voltage to [BatteryStatus].
 *
 * - Charging / Engine Running (>= 13.2V): estimatedPercent = 100, isCharging = true, HEALTHY_GREEN.
 * - Resting Voltage (Linear interpolation between key points):
 *   - >= 12.6V -> 100%
 *   - 12.4V -> 75%
 *   - 12.2V -> 50%
 *   - <= 12.0V -> 25% (scales down linearly to 0% at 11.5V)
 * - Health Level Thresholds (based on estimatedPercent):
 *   - >= 75% -> HEALTHY_GREEN
 *   - 50%..74% -> WARNING_YELLOW
 *   - 30%..49% -> LOW_RED
 *   - < 30% -> CRITICAL_FLASHING_RED
 */
fun mapVoltageToBatteryStatus(voltage: Float): BatteryStatus {
    if (voltage >= 13.2f) {
        return BatteryStatus(
            voltage = voltage,
            estimatedPercent = 100,
            isCharging = true,
            healthLevel = BatteryHealthLevel.HEALTHY_GREEN
        )
    }

    val estimatedPercent = when {
        voltage >= 12.6f -> 100
        voltage >= 12.4f -> lerpPercent(voltage, 12.4f, 12.6f, 75, 100)
        voltage >= 12.2f -> lerpPercent(voltage, 12.2f, 12.4f, 50, 75)
        voltage >= 12.0f -> lerpPercent(voltage, 12.0f, 12.2f, 25, 50)
        voltage >= 11.5f -> lerpPercent(voltage, 11.5f, 12.0f, 0, 25)
        else -> 0
    }.coerceIn(0, 100)

    val healthLevel = mapPercentToHealthLevel(estimatedPercent)

    return BatteryStatus(
        voltage = voltage,
        estimatedPercent = estimatedPercent,
        isCharging = false,
        healthLevel = healthLevel
    )
}

fun mapPercentToHealthLevel(estimatedPercent: Int): BatteryHealthLevel = when {
    estimatedPercent >= 75 -> BatteryHealthLevel.HEALTHY_GREEN
    estimatedPercent >= 50 -> BatteryHealthLevel.WARNING_YELLOW
    estimatedPercent >= 30 -> BatteryHealthLevel.LOW_RED
    else -> BatteryHealthLevel.CRITICAL_FLASHING_RED
}

private fun lerpPercent(
    voltage: Float,
    minV: Float,
    maxV: Float,
    minPercent: Int,
    maxPercent: Int
): Int {
    val fraction = ((voltage - minV) / (maxV - minV)).coerceIn(0f, 1f)
    return (minPercent + fraction * (maxPercent - minPercent)).roundToInt()
}
