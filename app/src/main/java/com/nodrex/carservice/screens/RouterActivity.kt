package com.nodrex.carservice.screens

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.nodrex.carservice.data.ObdSettingsRepository
import com.nodrex.carservice.services.CarUnlockAccessibilityService
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Transparent, no-UI trampoline Activity used solely to wake the screen, request keyguard
 * dismissal / trigger Auto-PIN unlock, launch Spotify & Waze, and finish immediately.
 *
 * CRITICAL: Never launches MainActivity and uses Theme.CarService.Transparent + noHistory + excludeFromRecents
 * so the CarService UI never appears in the foreground.
 */
class RouterActivity : ComponentActivity() {

    companion object {
        private const val SPOTIFY_MAX_RETRIES = 3
        private const val WAZE_MAX_RETRIES = 3
        private const val RETRY_DELAY_MS = 2000L

        private const val EXTEND_UNLOCK_WAIT_MS = 3500L
        private const val EXTEND_UNLOCK_POLL_INTERVAL_MS = 500L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(applicationContext)
        AppLogger.log("RouterActivity: === Transparent wake & unlock trampoline started ===")

        turnScreenOnImmediate()

        lifecycleScope.launch {
            try {
                waitForExtendUnlockAndAutoPin()

                val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                val isCurrentlyUnlocked = !keyguardManager.isDeviceLocked && !keyguardManager.isKeyguardLocked
                AppLogger.log(
                    "RouterActivity: Post-unlock status -> unlocked=$isCurrentlyUnlocked " +
                        "(isKeyguardLocked=${keyguardManager.isKeyguardLocked}, isDeviceLocked=${keyguardManager.isDeviceLocked})"
                )

                if (isCurrentlyUnlocked) {
                    // Phone is unlocked: launch Spotify & Waze with verification retries
                    for (i in 1..SPOTIFY_MAX_RETRIES) {
                        launchSpotify(openUiActivity = true)
                        delay(RETRY_DELAY_MS)
                        if (isAppInForeground("com.spotify.music")) {
                            AppLogger.log("RouterActivity: Spotify successfully launched on try $i")
                            break
                        }
                        AppLogger.log("RouterActivity: Spotify not detected in foreground, retrying ($i/$SPOTIFY_MAX_RETRIES)...")
                    }

                    for (i in 1..WAZE_MAX_RETRIES) {
                        launchWaze()
                        delay(RETRY_DELAY_MS)
                        if (isAppInForeground("com.waze")) {
                            AppLogger.log("RouterActivity: Waze successfully launched on try $i")
                            break
                        }
                        AppLogger.log("RouterActivity: Waze not detected in foreground, retrying ($i/$WAZE_MAX_RETRIES)...")
                    }

                    // Brief pause so Android completes the Waze activity transition before we close
                    delay(800)
                } else {
                    // Phone is still locked: play Spotify via background media keys ONLY (no Spotify UI)
                    // and issue a single Waze launch intent, then finish immediately without opening MainActivity!
                    AppLogger.log(
                        "RouterActivity: Device still locked -> sending background Spotify Media Play + single Waze launch, " +
                            "then finishing immediately (never opening MainActivity)"
                    )
                    launchSpotify(openUiActivity = false)
                    delay(500)
                    launchWaze()
                    delay(400)
                }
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
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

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
                val dismissDeferred = requestKeyguardDismissal(keyguardManager, "ExtendUnlock-Dismiss", finishOnFail = false)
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
            requestKeyguardDismissal(keyguardManager, "BringUpPinBouncer", finishOnFail = false)
            // Small pause for requestDismissKeyguard to begin animating bouncer; CarUnlockAccessibilityService
            // itself polls up to 3000ms (and swipes up if needed) until PIN keys have valid on-screen bounds.
            delay(400)
            val unlockedByPin = CarUnlockAccessibilityService.attemptAutoPinUnlock(applicationContext)
            AppLogger.log("RouterActivity: Auto-PIN Accessibility Service result = $unlockedByPin")
        } else {
            AppLogger.log(
                "RouterActivity: WARNING - Phone requires manual PIN unlock and Auto-PIN is not ready " +
                    "(autoUnlockEnabled=$isAutoUnlockEnabled, pinSaved=$isPinSaved, " +
                    "accessibilityConnected=$isAccessibilityActive). " +
                    "Skipping requestDismissKeyguard so Waze can launch cleanly without popping up CarService UI."
            )
        }
    }

    private fun requestKeyguardDismissal(
        keyguardManager: KeyguardManager,
        stage: String,
        finishOnFail: Boolean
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
                        if (finishOnFail && !isFinishing) {
                            finish()
                        }
                    }

                    override fun onDismissError() {
                        AppLogger.log(
                            "RouterActivity [$stage]: Keyguard dismiss ERROR (isKeyguardLocked=${keyguardManager.isKeyguardLocked}, isDeviceLocked=${keyguardManager.isDeviceLocked})"
                        )
                        result.complete(false)
                        if (finishOnFail && !isFinishing) {
                            finish()
                        }
                    }
                }
            )
        } else {
            result.complete(false)
        }
        return result
    }

    private fun launchSpotify(openUiActivity: Boolean) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val wasMusicActive = audioManager.isMusicActive
        AppLogger.log("RouterActivity: Launching Spotify (openUiActivity=$openUiActivity, musicActiveBefore=$wasMusicActive)...")
        try {
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))
            AppLogger.log("RouterActivity: Dispatched KEYCODE_MEDIA_PLAY via AudioManager")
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
        AppLogger.log("RouterActivity: Sent ACTION_MEDIA_BUTTON PLAY broadcasts to com.spotify.music (musicActiveNow=${audioManager.isMusicActive})")

        if (!openUiActivity) return

        try {
            val fallbackIntent = packageManager.getLaunchIntentForPackage("com.spotify.music")?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            if (fallbackIntent != null) {
                AppLogger.log("RouterActivity: Launching Spotify UI (component=${fallbackIntent.component})")
                startActivity(fallbackIntent)
            } else {
                AppLogger.log("RouterActivity: ERROR - Spotify launch intent is null (not installed or package visibility blocked)")
            }
        } catch (e: Exception) {
            AppLogger.log("RouterActivity: ERROR launching Spotify - ${e::class.simpleName}: ${e.message}")
            e.printStackTrace()
        }
    }

    private fun isAppInForeground(packageName: String): Boolean {
        try {
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            @Suppress("DEPRECATION")
            val usageAllowed = appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                this.packageName
            ) == AppOpsManager.MODE_ALLOWED

            if (!usageAllowed) {
                AppLogger.log("RouterActivity: WARNING - PACKAGE_USAGE_STATS permission is NOT granted; cannot detect foreground app '$packageName'")
                return false
            }

            val usageStatsManager = getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val endTime = System.currentTimeMillis()
            val startTime = endTime - 10_000
            val events = usageStatsManager.queryEvents(startTime, endTime)
            var currentForegroundApp: String? = null
            val recentResumed = mutableListOf<String>()
            val event = android.app.usage.UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED) {
                    currentForegroundApp = event.packageName
                    recentResumed.add(event.packageName)
                } else if (event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED) {
                    if (currentForegroundApp == event.packageName) {
                        currentForegroundApp = null
                    }
                }
            }
            val matched = currentForegroundApp == packageName
            val audioActive = (getSystemService(Context.AUDIO_SERVICE) as AudioManager).isMusicActive
            AppLogger.log(
                "RouterActivity: isAppInForeground($packageName) -> $matched " +
                    "(detected='${currentForegroundApp ?: "none"}', recentResumed=${recentResumed.takeLast(5)}, musicActive=$audioActive)"
            )
            return matched
        } catch (e: Exception) {
            AppLogger.log("RouterActivity: isAppInForeground($packageName) error -> ${e::class.simpleName}: ${e.message}")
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
            val resolved = deepLinkIntent.resolveActivity(packageManager)
            AppLogger.log("RouterActivity: Waze deep link resolved=$resolved")
            startActivity(deepLinkIntent)
            AppLogger.log("RouterActivity: Launched Waze via deep link")
        } catch (e: Exception) {
            AppLogger.log("RouterActivity: Deep link failed (${e::class.simpleName}: ${e.message}), trying package launch intent...")
            try {
                val wazeIntent = packageManager.getLaunchIntentForPackage("com.waze")?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
                if (wazeIntent != null) {
                    AppLogger.log("RouterActivity: Launching Waze UI (component=${wazeIntent.component})")
                    startActivity(wazeIntent)
                } else {
                    AppLogger.log("RouterActivity: ERROR - Waze launch intent is null (not installed or package visibility blocked)")
                }
            } catch (ex: Exception) {
                AppLogger.log("RouterActivity: ERROR launching Waze - ${ex::class.simpleName}: ${ex.message}")
                ex.printStackTrace()
            }
        }
    }
}
