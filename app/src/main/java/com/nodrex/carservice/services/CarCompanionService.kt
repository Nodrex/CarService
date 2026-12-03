package com.nodrex.carservice.services

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.nodrex.carservice.data.ObdSettingsRepository
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class CarCompanionService : CompanionDeviceService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        AppLogger.init(applicationContext)
        AppLogger.log("CarCompanionService: Device connected ($associationInfo)")
        scope.launch {
            val settings = ObdSettingsRepository(applicationContext).settingsFlow.first()
            if (!settings.isAnyFeatureEnabled) {
                AppLogger.log("CarCompanionService: Both Music/Maps and OBD are OFF -> ignoring device connection")
                return@launch
            }
            try {
                AppLogger.log("CarCompanionService: Starting CarAutomationService...")
                val serviceIntent = Intent(this@CarCompanionService, CarAutomationService::class.java)
                ContextCompat.startForegroundService(this@CarCompanionService, serviceIntent)
            } catch (e: Exception) {
                AppLogger.log("CarCompanionService: ERROR starting CarAutomationService -> ${e::class.simpleName}: ${e.message}")
            }
        }
    }

    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        AppLogger.init(applicationContext)
        AppLogger.log("CarCompanionService: Device disconnected ($associationInfo)")

        scope.launch {
            val settings = ObdSettingsRepository(applicationContext).settingsFlow.first()
            if (settings.isAutoOpenAppsEnabled) {
                // Pause Media
                try {
                    val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                    audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
                    AppLogger.log("CarCompanionService: Paused media playback via AudioManager")
                } catch (e: Exception) {
                    AppLogger.log("CarCompanionService: Error pausing media -> ${e::class.simpleName}: ${e.message}")
                }

                // Return to Home Screen (Simulate closing Waze)
                try {
                    val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    startActivity(homeIntent)
                    AppLogger.log("CarCompanionService: Returned to home screen")
                } catch (e: Exception) {
                    AppLogger.log("CarCompanionService: Error returning to home screen -> ${e::class.simpleName}: ${e.message}")
                }
            } else {
                AppLogger.log(
                    "CarCompanionService: Skipping media pause / home screen on disconnect (autoOpenApps=${settings.isAutoOpenAppsEnabled})"
                )
            }

            val serviceIntent = Intent(this@CarCompanionService, CarAutomationService::class.java)
            stopService(serviceIntent)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
