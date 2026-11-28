package com.nodrex.carservice.screens

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.nodrex.carservice.data.ObdSettingsRepository
import com.nodrex.carservice.services.CarUnlockAccessibilityService
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class RouterActivity : ComponentActivity() {

    companion object {
        private const val SPOTIFY_MAX_RETRIES = 3
        private const val WAZE_MAX_RETRIES = 5
        private const val RETRY_DELAY_MS = 2500L

        private const val EXTEND_UNLOCK_WAIT_MS = 3500L
        private const val EXTEND_UNLOCK_POLL_INTERVAL_MS = 500L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(applicationContext)
        AppLogger.log("RouterActivity: === Screen wake & unlock sequence initiated ===")

        turnScreenOnImmediate()

        lifecycleScope.launch {
            waitForExtendUnlockAndAutoPin()

            val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val isCurrentlyUnlocked = !keyguardManager.isDeviceLocked && !keyguardManager.isKeyguardLocked

            var spotifyStarted = false
            if (isCurrentlyUnlocked) {
                for (i in 1..SPOTIFY_MAX_RETRIES) {
                    launchSpotify(openUiActivity = true)
                    delay(RETRY_DELAY_MS)
                    if (isAppInForeground("com.spotify.music")) {
                        spotifyStarted = true
                        AppLogger.log("RouterActivity: Spotify successfully launched on try $i")
                        break
                    }
                    AppLogger.log("RouterActivity: Spotify not detected in foreground, retrying ($i/$SPOTIFY_MAX_RETRIES)...")
                }
            } else {
                // Device is still locked: start Spotify playback via background media keys ONLY
                // so Android doesn't pop up the PIN screen over Waze!
                AppLogger.log("RouterActivity: Device still locked -> starting Spotify playback via background Media Keys (skipping Spotify UI activity)")
                launchSpotify(openUiActivity = false)
                spotifyStarted = true
                delay(800)
            }

            var wazeStarted = false
            for (i in 1..WAZE_MAX_RETRIES) {
                launchWaze()
                delay(RETRY_DELAY_MS)
                if (isAppInForeground("com.waze")) {
                    wazeStarted = true
                    AppLogger.log("RouterActivity: Waze successfully launched on try $i")
                    break
                }
                AppLogger.log("RouterActivity: Waze not detected in foreground, retrying ($i/$WAZE_MAX_RETRIES)...")
            }

            if (!spotifyStarted || !wazeStarted) {
                AppLogger.log("RouterActivity: Failed to launch apps after all retries. Opening CarConnect fallback UI.")
                val fallbackIntent = Intent(this@RouterActivity, com.nodrex.carservice.MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(fallbackIntent)
            }

            // Wait before finishing so Android doesn't cancel the activity transition
            delay(1500)
            AppLogger.log("RouterActivity: === Sequence complete, finishing RouterActivity ===")
            finish()
        }
    }

    @Suppress("DEPRECATION")
    private fun turnScreenOnImmediate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isInteractive) {
                val screenWakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "CarService::ScreenWakeUpLock"
                )
                screenWakeLock.acquire(8_000L)
                AppLogger.log("RouterActivity: Acquired 8s SCREEN_BRIGHT_WAKE_LOCK to wake display")
            } else {
                AppLogger.log("RouterActivity: Display is already interactive (screen ON)")
            }
        } catch (e: Exception) {
            AppLogger.log("RouterActivity: WakeLock warning - ${e.message}")
        }
    }

    /**
     * 1. Waits up to 3.5 seconds (polling every 500ms) for Android's Extend Unlock (Smart Lock)
     *    to verify the car's Bluetooth trust.
     * 2. If the phone is already unlocked by Extend Unlock (`isDeviceLocked == false`), dismisses
     *    the swipe keyguard cleanly.
     * 3. If the phone is still security-locked (`isDeviceLocked == true`), requests the PIN pad
     *    bouncer and triggers [CarUnlockAccessibilityService.attemptAutoPinUnlock] using the PIN
     *    compiled from `pin.json` (`BuildConfig.DEVICE_PIN`).
     */
    private suspend fun waitForExtendUnlockAndAutoPin() {
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val initialKeyguardLocked = keyguardManager.isKeyguardLocked
        val initialDeviceLocked = keyguardManager.isDeviceLocked
        val initialDeviceSecure = keyguardManager.isDeviceSecure

        val settings = ObdSettingsRepository(applicationContext).settingsFlow.first()
        val isAutoUnlockEnabled = settings.isAutoUnlockEnabled
        val isPinSaved = settings.savedPin.isNotBlank()
        val isAccessibilityActive = CarUnlockAccessibilityService.isServiceConnected()

        AppLogger.log(
            "RouterActivity: Initial Lock State -> isKeyguardLocked=$initialKeyguardLocked, " +
                "isDeviceLocked=$initialDeviceLocked, isDeviceSecure=$initialDeviceSecure, " +
                "autoUnlockEnabled=$isAutoUnlockEnabled, pinSaved=$isPinSaved, " +
                "accessibilityConnected=$isAccessibilityActive"
        )

        if (!initialKeyguardLocked && !initialDeviceLocked) {
            AppLogger.log("RouterActivity: Phone is already unlocked; proceeding immediately")
            return
        }

        val canAutoEnterPin = isAutoUnlockEnabled && isPinSaved && isAccessibilityActive
        val maxExtendUnlockWait = if (canAutoEnterPin) 1500L else EXTEND_UNLOCK_WAIT_MS

        AppLogger.log(
            "RouterActivity: Waiting up to ${maxExtendUnlockWait}ms for Extend Unlock (canAutoEnterPin=$canAutoEnterPin)..."
        )

        var elapsed = 0L
        while (elapsed < maxExtendUnlockWait) {
            delay(EXTEND_UNLOCK_POLL_INTERVAL_MS)
            elapsed += EXTEND_UNLOCK_POLL_INTERVAL_MS

            val kLocked = keyguardManager.isKeyguardLocked
            val dLocked = keyguardManager.isDeviceLocked
            AppLogger.log(
                "RouterActivity: Extend Unlock check @ ${elapsed}ms -> isKeyguardLocked=$kLocked, isDeviceLocked=$dLocked"
            )

            if (!dLocked) {
                AppLogger.log("RouterActivity: Extend Unlock verified trusted device after ${elapsed}ms!")
                break
            }
        }

        if (!keyguardManager.isDeviceLocked) {
            if (keyguardManager.isKeyguardLocked) {
                requestKeyguardDismissal(keyguardManager, "ExtendUnlock-Dismiss")
                delay(500)
            }
            return
        }

        // Device is still security-locked (first unlock required by Android).
        if (canAutoEnterPin) {
            AppLogger.log("RouterActivity: Device requires first unlock -> bringing up PIN pad and running Auto-PIN Accessibility Service...")
            requestKeyguardDismissal(keyguardManager, "BringUpPinBouncer")
            delay(650)
            val unlockedByPin = CarUnlockAccessibilityService.attemptAutoPinUnlock(applicationContext)
            AppLogger.log("RouterActivity: Auto-PIN Accessibility Service result = $unlockedByPin")
        } else {
            AppLogger.log(
                "RouterActivity: WARNING - Phone requires manual PIN unlock and Auto-PIN is not ready " +
                    "(autoUnlockEnabled=$isAutoUnlockEnabled, pinSaved=$isPinSaved, " +
                    "accessibilityConnected=$isAccessibilityActive). " +
                    "Skipping requestDismissKeyguard so Waze can still open over the lock screen."
            )
        }
    }

    private fun requestKeyguardDismissal(keyguardManager: KeyguardManager, stage: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            keyguardManager.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        AppLogger.log("RouterActivity [$stage]: Keyguard dismiss SUCCEEDED (screen fully unlocked)")
                    }

                    override fun onDismissCancelled() {
                        AppLogger.log("RouterActivity [$stage]: Keyguard dismiss CANCELLED")
                    }

                    override fun onDismissError() {
                        AppLogger.log(
                            "RouterActivity [$stage]: Keyguard dismiss ERROR (isKeyguardLocked=${keyguardManager.isKeyguardLocked}, isDeviceLocked=${keyguardManager.isDeviceLocked})"
                        )
                    }
                }
            )
        }
    }

    private fun launchSpotify(openUiActivity: Boolean) {
        AppLogger.log("RouterActivity: Launching Spotify (openUiActivity=$openUiActivity)...")
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
        } catch (e: Exception) {
            AppLogger.log("RouterActivity: AudioManager media play key error - ${e.message}")
        }

        val downIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
            putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            `package` = "com.spotify.music"
        }
        sendOrderedBroadcast(downIntent, null)

        val upIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
            putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
            `package` = "com.spotify.music"
        }
        sendOrderedBroadcast(upIntent, null)

        if (!openUiActivity) return

        try {
            val fallbackIntent = packageManager.getLaunchIntentForPackage("com.spotify.music")?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            if (fallbackIntent != null) {
                AppLogger.log("RouterActivity: Launching Spotify UI")
                startActivity(fallbackIntent)
            } else {
                AppLogger.log("RouterActivity: ERROR - Spotify not found on device!")
            }
        } catch (e: Exception) {
            AppLogger.log("RouterActivity: ERROR launching Spotify - $e")
            e.printStackTrace()
        }
    }

    private fun isAppInForeground(packageName: String): Boolean {
        try {
            val usageStatsManager = getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val endTime = System.currentTimeMillis()
            val startTime = endTime - 10000
            val events = usageStatsManager.queryEvents(startTime, endTime)
            var currentForegroundApp: String? = null
            val event = android.app.usage.UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED) {
                    currentForegroundApp = event.packageName
                } else if (event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED) {
                    if (currentForegroundApp == event.packageName) {
                        currentForegroundApp = null
                    }
                }
            }
            return currentForegroundApp == packageName
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
    }

    private fun launchWaze() {
        AppLogger.log("RouterActivity: Launching Waze...")
        try {
            val deepLinkIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("waze://")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                `package` = "com.waze"
            }
            startActivity(deepLinkIntent)
            AppLogger.log("RouterActivity: Launched Waze via deep link")
        } catch (e: Exception) {
            AppLogger.log("RouterActivity: Deep link failed (${e.message}), trying package launch intent...")
            try {
                val wazeIntent = packageManager.getLaunchIntentForPackage("com.waze")?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
                if (wazeIntent != null) {
                    AppLogger.log("RouterActivity: Launching Waze UI")
                    startActivity(wazeIntent)
                } else {
                    AppLogger.log("RouterActivity: ERROR - Waze not found on device!")
                }
            } catch (ex: Exception) {
                AppLogger.log("RouterActivity: ERROR launching Waze - $ex")
                ex.printStackTrace()
            }
        }
    }
}
