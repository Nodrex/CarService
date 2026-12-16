package com.nodrex.carservice.screens

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.nodrex.carservice.data.ObdSettingsRepository
import com.nodrex.carservice.services.CarAutomationService
import com.nodrex.carservice.services.CarUnlockAccessibilityService
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Transparent, non-touchable trampoline Activity used solely to wake the screen,
 * trigger Extend Unlock / Auto-PIN unlock, hand off Spotify -> Waze orchestration
 * to [CarAutomationService], and finish immediately.
 *
 * CRITICAL:
 * - Uses FLAG_NOT_TOUCHABLE so swipe-up / PIN tap gestures from CarUnlockAccessibilityService
 *   pass straight through to SystemUI's lock screen.
 * - Hands off Spotify & Waze launching to [CarAutomationService] so launching Spotify
 *   never cancels Waze launching.
 * - Never launches MainActivity.
 */
class RouterActivity : ComponentActivity() {

    companion object {
        private const val EXTEND_UNLOCK_WAIT_MS = 3500L
        private const val EXTEND_UNLOCK_POLL_INTERVAL_MS = 500L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(applicationContext)
        AppLogger.log("RouterActivity: === Transparent wake & unlock trampoline started ===")

        turnScreenOnImmediate()

        lifecycleScope.launch {
            var isCurrentlyUnlocked = false
            try {
                waitForExtendUnlockAndAutoPin()

                val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                isCurrentlyUnlocked = !keyguardManager.isDeviceLocked && !keyguardManager.isKeyguardLocked
                AppLogger.log(
                    "RouterActivity: Post-unlock status -> unlocked=$isCurrentlyUnlocked " +
                        "(isKeyguardLocked=${keyguardManager.isKeyguardLocked}, isDeviceLocked=${keyguardManager.isDeviceLocked})"
                )

                // Hand off Spotify -> Waze launching to CarAutomationService so launching Spotify UI
                // cannot kill or block the subsequent Waze launch.
                AppLogger.log("RouterActivity: Handing off Spotify -> Waze launch to CarAutomationService (unlocked=$isCurrentlyUnlocked)")
                CarAutomationService.requestLaunchDrivingApps(applicationContext, isCurrentlyUnlocked)
                delay(250)
            } finally {
                AppLogger.log("RouterActivity: === Finishing transparent trampoline Activity ===")
                if (!isFinishing) {
                    finish()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        AppLogger.log(
            "RouterActivity: onResume() | interactive=${pm.isInteractive}, " +
                "isKeyguardLocked=${km.isKeyguardLocked}, isDeviceLocked=${km.isDeviceLocked}"
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        AppLogger.log(
            "RouterActivity: onWindowFocusChanged(hasFocus=$hasFocus) | " +
                "isKeyguardLocked=${km.isKeyguardLocked}, isDeviceLocked=${km.isDeviceLocked}"
        )
    }

    override fun onPause() {
        AppLogger.log("RouterActivity: onPause()")
        super.onPause()
    }

    override fun onStop() {
        AppLogger.log("RouterActivity: onStop()")
        super.onStop()
    }

    override fun onDestroy() {
        AppLogger.log("RouterActivity: onDestroy()")
        super.onDestroy()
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
        // FLAG_NOT_TOUCHABLE ensures every Accessibility swipe/tap passes straight through to SystemUI!
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        )

        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isInteractive) {
                val screenWakeLock = powerManager.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "CarService::ScreenWakeUpLock"
                )
                screenWakeLock.acquire(10_000L)
                AppLogger.log("RouterActivity: Acquired 10s SCREEN_BRIGHT_WAKE_LOCK to wake display")
            } else {
                AppLogger.log("RouterActivity: Display is already interactive (screen ON)")
            }
        } catch (e: Exception) {
            AppLogger.log("RouterActivity: WakeLock warning - ${e.message}")
        }
    }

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
        val maxExtendUnlockWait = if (canAutoEnterPin) 1200L else EXTEND_UNLOCK_WAIT_MS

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
                val dismissDeferred = requestKeyguardDismissal(keyguardManager, "ExtendUnlock-Dismiss")
                delay(500)
                if (!dismissDeferred.isCompleted) {
                    AppLogger.log("RouterActivity: ExtendUnlock dismiss still pending after 500ms")
                }
            }
            return
        }

        // Device is still security-locked (first unlock required by Android).
        if (canAutoEnterPin) {
            AppLogger.log("RouterActivity: Device requires first unlock -> requesting PIN bouncer and invoking CarUnlockAccessibilityService...")
            requestKeyguardDismissal(keyguardManager, "BringUpPinBouncer")
            delay(450)
            val unlockedByPin = CarUnlockAccessibilityService.attemptAutoPinUnlock(applicationContext)
            AppLogger.log("RouterActivity: Auto-PIN Accessibility Service result = $unlockedByPin")
        } else {
            AppLogger.log(
                "RouterActivity: WARNING - Phone requires manual PIN unlock and Auto-PIN is not ready " +
                    "(autoUnlockEnabled=$isAutoUnlockEnabled, pinSaved=$isPinSaved, " +
                    "accessibilityConnected=$isAccessibilityActive)."
            )
        }
    }

    private fun requestKeyguardDismissal(
        keyguardManager: KeyguardManager,
        stage: String
    ): CompletableDeferred<Boolean> {
        val result = CompletableDeferred<Boolean>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            keyguardManager.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        AppLogger.log("RouterActivity [$stage]: Keyguard dismiss SUCCEEDED (screen fully unlocked)")
                        result.complete(true)
                    }

                    override fun onDismissCancelled() {
                        AppLogger.log("RouterActivity [$stage]: Keyguard dismiss CANCELLED")
                        result.complete(false)
                    }

                    override fun onDismissError() {
                        AppLogger.log(
                            "RouterActivity [$stage]: Keyguard dismiss ERROR (isKeyguardLocked=${keyguardManager.isKeyguardLocked}, isDeviceLocked=${keyguardManager.isDeviceLocked})"
                        )
                        result.complete(false)
                    }
                }
            )
        } else {
            result.complete(false)
        }
        return result
    }
}
