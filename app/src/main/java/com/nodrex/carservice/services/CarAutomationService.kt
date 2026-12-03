package com.nodrex.carservice.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.nodrex.carservice.R
import com.nodrex.carservice.data.ObdSettingsRepository
import com.nodrex.carservice.obd.BatteryHealthLevel
import com.nodrex.carservice.obd.ObdCheckResult
import com.nodrex.carservice.obd.ObdManager
import com.nodrex.carservice.obd.ObdStatusTracker
import com.nodrex.carservice.screens.RouterActivity
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import kotlin.math.roundToInt

class CarAutomationService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var obdSettingsRepository: ObdSettingsRepository
    private lateinit var obdManager: ObdManager
    private val obdCheckMutex = Mutex()

    private var settingsObserverJob: Job? = null
    private var pollingJob: Job? = null
    private var flashingJob: Job? = null
    private var volumeJob: Job? = null
    private var isServiceForegroundStarted = false

    // Latest notification display state (preserved when OBD checks fail)
    private var currentNotificationText: String = DEFAULT_CONTENT_TEXT
    private var currentNotificationColor: Int? = null
    private var isInitialConnectDelayPending: Boolean = true
    private var hasCompletedInitialObdCheckForSession: Boolean = false

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "CarServiceChannel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_RUN_OBD_CHECK_NOW = "com.nodrex.carservice.action.RUN_OBD_CHECK_NOW"

        private const val DEFAULT_CONTENT_TITLE = "Car Mode Active"
        private const val DEFAULT_CONTENT_TEXT = "Car Service Active"

        private const val INITIAL_ECU_BOOT_DELAY_MS = 10_000L
        private const val FLASH_INTERVAL_MS = 1_000L
        private const val MAX_FLASH_DURATION_MS = 5_000L

        private val COLOR_HEALTHY_GREEN = Color.parseColor("#2E7D32")
        private val COLOR_WARNING_YELLOW = Color.parseColor("#F9A825")
        private val COLOR_LOW_RED = Color.parseColor("#C62828")
        private val COLOR_CRITICAL_BRIGHT_RED = Color.parseColor("#FF1744")
        private val COLOR_CRITICAL_DARK_RED = Color.parseColor("#4A0000")

        private val _isRunningFlow = MutableStateFlow(false)
        val isRunningFlow: StateFlow<Boolean> = _isRunningFlow.asStateFlow()

        @Volatile
        var isRunning: Boolean = false
            private set(value) {
                field = value
                _isRunningFlow.value = value
            }

        /**
         * Helper to trigger an immediate manual OBD-II check from the UI or other components.
         */
        fun triggerObdCheckNow(context: Context) {
            val intent = Intent(context, CarAutomationService::class.java).apply {
                action = ACTION_RUN_OBD_CHECK_NOW
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    override fun onCreate() {
        AppLogger.init(applicationContext)
        AppLogger.log("CarAutomationService: Service starting...")
        super.onCreate()
        isRunning = true
        obdSettingsRepository = ObdSettingsRepository(applicationContext)
        obdManager = ObdManager(applicationContext)
        startObservingObdSettings()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val isManualObdCheck = intent?.action == ACTION_RUN_OBD_CHECK_NOW
        AppLogger.log("CarAutomationService: onStartCommand(action=${intent?.action}, isForeground=$isServiceForegroundStarted)")

        if (!isServiceForegroundStarted) {
            isServiceForegroundStarted = true
            startForegroundServiceWithNotification(shouldCheckAutoLaunch = !isManualObdCheck)
            acquireWakeLock()
            if (!isManualObdCheck) {
                applyAutoBluetoothMediaVolume()
            }
        } else if (!isManualObdCheck) {
            // Re-triggered by car connection while already running
            hasCompletedInitialObdCheckForSession = false
            isInitialConnectDelayPending = true
            applyAutoBluetoothMediaVolume()
            maybeLaunchRouterActivity()
            scope.launch {
                val settings = obdSettingsRepository.settingsFlow.first()
                if (settings.isObdEnabled) {
                    startObdMonitoring(
                        isPeriodicPollingEnabled = settings.isPeriodicPollingEnabled,
                        intervalMs = settings.effectivePollingIntervalMs,
                        intervalDisplay = settings.effectiveIntervalDisplay,
                        deviceAddress = settings.obdDeviceAddress
                    )
                }
            }
        }

        if (isManualObdCheck) {
            AppLogger.log("CarAutomationService: Manual OBD check requested via ACTION_RUN_OBD_CHECK_NOW")
            runObdCheckNow()
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun runObdCheckNow() {
        scope.launch {
            val settings = obdSettingsRepository.settingsFlow.first()
            AppLogger.log(
                "CarAutomationService: Starting immediate OBD check (targetMac=${settings.obdDeviceAddress ?: "Auto-detect"})"
            )
            performSingleObdCheck(settings.obdDeviceAddress)
        }
    }

    private fun startObservingObdSettings() {
        settingsObserverJob?.cancel()
        settingsObserverJob = scope.launch {
            obdSettingsRepository.settingsFlow
                .distinctUntilChanged()
                .collectLatest { settings ->
                    AppLogger.log(
                        "CarAutomationService: Settings updated -> autoOpenApps=${settings.isAutoOpenAppsEnabled}, " +
                            "obdEnabled=${settings.isObdEnabled}, periodic=${settings.isPeriodicPollingEnabled}, " +
                            "interval=${settings.effectiveIntervalDisplay}"
                    )

                    if (!settings.isAnyFeatureEnabled) {
                        AppLogger.log("CarAutomationService: Both Music/Maps and OBD are OFF -> stopping CarAutomationService")
                        stopPeriodicObdPollingAndResetNotification()
                        stopSelf()
                        return@collectLatest
                    }

                    if (settings.isObdEnabled) {
                        startObdMonitoring(
                            isPeriodicPollingEnabled = settings.isPeriodicPollingEnabled,
                            intervalMs = settings.effectivePollingIntervalMs,
                            intervalDisplay = settings.effectiveIntervalDisplay,
                            deviceAddress = settings.obdDeviceAddress
                        )
                    } else {
                        AppLogger.log("CarAutomationService: OBD polling disabled; reverting notification to default")
                        stopPeriodicObdPollingAndResetNotification()
                    }
                }
        }
    }

    private fun startObdMonitoring(
        isPeriodicPollingEnabled: Boolean,
        intervalMs: Long,
        intervalDisplay: String,
        deviceAddress: String?
    ) {
        pollingJob?.cancel()
        pollingJob = scope.launch {
            if (!isPeriodicPollingEnabled) {
                if (hasCompletedInitialObdCheckForSession) {
                    AppLogger.log("CarAutomationService: Periodic interval check disabled and initial OBD check already completed for this connection -> stopping OBD polling")
                    return@launch
                }
                if (isInitialConnectDelayPending) {
                    isInitialConnectDelayPending = false
                    AppLogger.log("CarAutomationService: Waiting ${INITIAL_ECU_BOOT_DELAY_MS / 1000}s for car ECU boot before single OBD scan...")
                    delay(INITIAL_ECU_BOOT_DELAY_MS)
                }
                AppLogger.log("CarAutomationService: Running single one-time OBD check (periodic interval check disabled)...")
                performSingleObdCheck(deviceAddress)
                hasCompletedInitialObdCheckForSession = true
                AppLogger.log("CarAutomationService: Single one-time OBD check finished -> stopping further OBD checks for this connection")
                return@launch
            }

            if (isInitialConnectDelayPending) {
                isInitialConnectDelayPending = false
                AppLogger.log("CarAutomationService: Waiting ${INITIAL_ECU_BOOT_DELAY_MS / 1000}s for car ECU boot before initial OBD scan...")
                delay(INITIAL_ECU_BOOT_DELAY_MS)
            }

            while (isActive) {
                performSingleObdCheck(deviceAddress)
                hasCompletedInitialObdCheckForSession = true
                val safeIntervalMs = intervalMs.coerceAtLeast(1_000L)
                AppLogger.log("CarAutomationService: Next periodic OBD poll scheduled in $intervalDisplay (${safeIntervalMs}ms)")
                delay(safeIntervalMs)
            }
        }
    }

    private fun stopPeriodicObdPollingAndResetNotification() {
        pollingJob?.cancel()
        pollingJob = null
        hasCompletedInitialObdCheckForSession = false
        cancelFlashingJob()
        currentNotificationText = DEFAULT_CONTENT_TEXT
        currentNotificationColor = null
        postNotificationUpdate(contentText = currentNotificationText, colorInt = null)
    }

    private suspend fun performSingleObdCheck(deviceAddress: String?) {
        obdCheckMutex.withLock {
            AppLogger.log("CarAutomationService: Beginning OBD diagnostic check (overrideMac=${deviceAddress ?: "null"})...")
            ObdStatusTracker.onScanStarted()
            val result = obdManager.runDiagnosticCheck(overrideMacAddress = deviceAddress)
            result.fold(
                onSuccess = { checkResult ->
                    AppLogger.log(
                        "CarAutomationService: OBD check succeeded -> battery=${checkResult.batteryStatus}, " +
                            "evapDtcs=${checkResult.evapDtcs}, nonEvapDtcs=${checkResult.nonEvapDtcs}, evapCleared=${checkResult.evapCodesCleared}"
                    )
                    ObdStatusTracker.onScanSucceeded(checkResult)
                    applyObdCheckResultToNotification(checkResult)
                },
                onFailure = { error ->
                    ObdStatusTracker.onScanFailed(error.message ?: "Adapter not connected")
                    // CRITICAL Fallback Rule: Do NOT change the notification color or overwrite it with an error.
                    AppLogger.log(
                        "CarAutomationService: OBD check failed (${error::class.simpleName}: ${error.message}); " +
                            "keeping existing notification unchanged (text='$currentNotificationText', color=${currentNotificationColor?.let { String.format("#%06X", 0xFFFFFF and it) } ?: "default"})"
                    )
                }
            )
        }
    }

    private fun applyObdCheckResultToNotification(result: ObdCheckResult) {
        val battery = result.batteryStatus
        val hasNonEvapFault = result.hasNonEvapFault

        val batterySuffix = if (battery != null) {
            val formattedVoltage = String.format(Locale.US, "%.1fV", battery.voltage)
            " • Battery: $formattedVoltage (${battery.estimatedPercent}%)"
        } else {
            ""
        }

        if (hasNonEvapFault) {
            val nonEvapText = result.nonEvapDtcs.joinToString(", ")
            val newContentText = "ENGINE ALERT: $nonEvapText (Not Cleared)$batterySuffix"
            currentNotificationText = newContentText
            AppLogger.log(
                "CarAutomationService: Non-EVAP fault detected ($nonEvapText) -> triggering critical flashing red alert notification"
            )
            startCriticalFlashingNotification(newContentText)
            return
        }

        if (battery == null) {
            AppLogger.log("CarAutomationService: Battery voltage missing from result; preserving previous notification color")
            if (result.evapCodesCleared) {
                currentNotificationText = "Car Service Active • EVAP Cleared"
                postNotificationUpdate(currentNotificationText, currentNotificationColor)
            }
            return
        }

        val formattedVoltage = String.format(Locale.US, "%.1fV", battery.voltage)
        val evapSuffix = if (result.evapCodesCleared) " • EVAP Cleared" else ""
        val newContentText = "Car Service Active • Battery: $formattedVoltage (${battery.estimatedPercent}%)$evapSuffix"
        currentNotificationText = newContentText

        AppLogger.log(
            "CarAutomationService: Applying notification state -> text='$newContentText', health=${battery.healthLevel}"
        )

        if (battery.healthLevel == BatteryHealthLevel.CRITICAL_FLASHING_RED) {
            startCriticalFlashingNotification(newContentText)
        } else {
            cancelFlashingJob()
            val targetColor = when (battery.healthLevel) {
                BatteryHealthLevel.HEALTHY_GREEN -> COLOR_HEALTHY_GREEN
                BatteryHealthLevel.WARNING_YELLOW -> COLOR_WARNING_YELLOW
                BatteryHealthLevel.LOW_RED -> COLOR_LOW_RED
                BatteryHealthLevel.CRITICAL_FLASHING_RED -> COLOR_LOW_RED
            }
            currentNotificationColor = targetColor
            postNotificationUpdate(newContentText, targetColor)
        }
    }

    /**
     * Toggles the notification color every 1000ms between bright Red (#FF1744) and dark Red/Black (#4A0000)
     * for a maximum of 5 seconds, then remains solid red until the battery health changes or the service stops.
     */
    private fun startCriticalFlashingNotification(contentText: String) {
        cancelFlashingJob()
        AppLogger.log("CarAutomationService: Battery critical (<30%)! Starting 5-second flashing notification sequence")
        flashingJob = scope.launch {
            val startTime = System.currentTimeMillis()
            var useBrightRed = true

            while (isActive && (System.currentTimeMillis() - startTime) < MAX_FLASH_DURATION_MS) {
                val flashColor = if (useBrightRed) COLOR_CRITICAL_BRIGHT_RED else COLOR_CRITICAL_DARK_RED
                currentNotificationColor = flashColor
                postNotificationUpdate(contentText, flashColor)
                useBrightRed = !useBrightRed
                delay(FLASH_INTERVAL_MS)
            }

            if (isActive) {
                currentNotificationColor = COLOR_LOW_RED
                postNotificationUpdate(contentText, COLOR_LOW_RED)
                AppLogger.log("CarAutomationService: Critical battery flash finished (5s max); holding solid red notification")
            }
        }
    }

    private fun cancelFlashingJob() {
        if (flashingJob?.isActive == true) {
            AppLogger.log("CarAutomationService: Stopping critical notification flashing job")
        }
        flashingJob?.cancel()
        flashingJob = null
    }

    @SuppressLint("MissingPermission")
    private fun startForegroundServiceWithNotification(shouldCheckAutoLaunch: Boolean) {
        ensureNotificationChannel()
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelImportance = notificationManager.getNotificationChannel(NOTIFICATION_CHANNEL_ID)?.importance
        AppLogger.log(
            "CarAutomationService: Starting foreground notification | " +
                "areNotificationsEnabled=${notificationManager.areNotificationsEnabled()}, " +
                "channelImportance=$channelImportance, shouldCheckAutoLaunch=$shouldCheckAutoLaunch"
        )
        val notification = buildNotification(
            contentText = currentNotificationText,
            colorInt = currentNotificationColor
        )

        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        )

        if (shouldCheckAutoLaunch) {
            maybeLaunchRouterActivity()
        }
    }

    private fun applyAutoBluetoothMediaVolume() {
        volumeJob?.cancel()
        volumeJob = scope.launch {
            try {
                val settings = obdSettingsRepository.settingsFlow.first()
                if (!settings.isAutoMediaVolumeEnabled) {
                    AppLogger.log("CarAutomationService: Auto Media Volume is OFF -> skipping volume adjustment")
                    return@launch
                }

                val targetPercent = settings.autoMediaVolumePercent.coerceIn(10, 100)
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

                // Wait up to 4.5s for Bluetooth A2DP media route to finish connecting
                // so we adjust Bluetooth volume and NEVER blast the phone speaker.
                var btAudioConnected = hasBluetoothMediaOutput(audioManager)
                var waitedMs = 0L
                while (!btAudioConnected && waitedMs < 4_500L && isActive) {
                    delay(500L)
                    waitedMs += 500L
                    btAudioConnected = hasBluetoothMediaOutput(audioManager)
                }

                if (!btAudioConnected) {
                    AppLogger.log(
                        "CarAutomationService: Auto Media Volume skipped after ${waitedMs}ms -> no Bluetooth media (A2DP/BLE) output active (keeping phone speaker unchanged)"
                    )
                    return@launch
                }

                val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val targetIndex = ((maxVolume * targetPercent) / 100f).roundToInt().coerceIn(0, maxVolume)
                val beforeIndex = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, 0)
                val afterFirst = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                AppLogger.log(
                    "CarAutomationService: Auto Media Volume applied (waited=${waitedMs}ms) -> " +
                        "target=$targetPercent% ($targetIndex/$maxVolume), before=$beforeIndex/$maxVolume, after=$afterFirst/$maxVolume"
                )

                // Re-verify once after 1.5s in case Bluetooth Absolute Volume handshake overrides the first call
                delay(1_500L)
                if (isActive && hasBluetoothMediaOutput(audioManager)) {
                    val currentIndex = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    if (currentIndex < targetIndex) {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, 0)
                        val afterSecond = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                        AppLogger.log(
                            "CarAutomationService: Auto Media Volume re-applied after A2DP sync -> " +
                                "was=$currentIndex/$maxVolume, now=$afterSecond/$maxVolume"
                        )
                    }
                }
            } catch (e: Exception) {
                AppLogger.log("CarAutomationService: Auto Media Volume error -> ${e::class.simpleName}: ${e.message}")
            }
        }
    }

    private fun hasBluetoothMediaOutput(audioManager: AudioManager): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { device ->
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                device.type == AudioDeviceInfo.TYPE_BLE_BROADCAST
        }
    }

    private fun maybeLaunchRouterActivity() {
        scope.launch {
            val settings = obdSettingsRepository.settingsFlow.first()
            if (!settings.isAnyFeatureEnabled) {
                AppLogger.log("CarAutomationService: Both Music/Maps and OBD are OFF -> stopping service")
                stopSelf()
                return@launch
            }
            if (!settings.isAutoOpenAppsEnabled) {
                AppLogger.log("CarAutomationService: Auto-open Spotify & Waze is disabled -> skipping RouterActivity launch")
                return@launch
            }
            try {
                AppLogger.log("CarAutomationService: Starting RouterActivity directly via BAL exemption...")
                val routerIntent = Intent(this@CarAutomationService, RouterActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(routerIntent)
            } catch (e: Exception) {
                AppLogger.log("CarAutomationService: Failed to start RouterActivity - ${e.message}")
                e.printStackTrace()
            }
        }
    }

    private fun ensureNotificationChannel() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Car Automation Service",
            NotificationManager.IMPORTANCE_LOW
        )
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String, colorInt: Int?): Notification {
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(DEFAULT_CONTENT_TITLE)
            .setContentText(contentText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (colorInt != null) {
            builder.setColor(colorInt)
            builder.setColorized(true)
        } else {
            builder.setColorized(false)
        }

        return builder.build()
    }

    @SuppressLint("MissingPermission")
    private fun postNotificationUpdate(contentText: String, colorInt: Int?) {
        if (!isServiceForegroundStarted) return
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = buildNotification(contentText, colorInt)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarService::AutomationWakeLock")
        wakeLock?.acquire()
        AppLogger.log("CarAutomationService: WakeLock acquired")
    }

    override fun onDestroy() {
        AppLogger.log("CarAutomationService: Service stopping (onDestroy)")
        isRunning = false
        super.onDestroy()
        cancelFlashingJob()
        volumeJob?.cancel()
        pollingJob?.cancel()
        settingsObserverJob?.cancel()
        scope.cancel()

        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                AppLogger.log("CarAutomationService: WakeLock released")
            }
        }
    }
}
