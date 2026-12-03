package com.nodrex.carservice.services

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.nodrex.carservice.data.ObdSettings
import com.nodrex.carservice.data.ObdSettingsRepository
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

abstract class BaseSettingTileService : TileService() {

    private var scope: CoroutineScope? = null
    private var collectJob: Job? = null
    protected lateinit var repository: ObdSettingsRepository

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(applicationContext)
        repository = ObdSettingsRepository(applicationContext)
    }

    override fun onStartListening() {
        super.onStartListening()
        val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = tileScope
        collectJob = tileScope.launch {
            repository.settingsFlow.collectLatest { settings ->
                qsTile?.let { tile ->
                    bindTileState(tile, settings)
                    tile.updateTile()
                }
            }
        }
    }

    override fun onStopListening() {
        super.onStopListening()
        collectJob?.cancel()
        collectJob = null
        scope?.cancel()
        scope = null
    }

    override fun onClick() {
        super.onClick()
        val clickScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        clickScope.launch {
            val currentSettings = repository.settingsFlow.first()
            onToggleRequested(currentSettings)
            val updated = repository.settingsFlow.first()
            if (!updated.isAnyFeatureEnabled && CarAutomationService.isRunning) {
                AppLogger.log("QuickTile: Both Music/Maps and OBD are OFF -> stopping CarAutomationService")
                applicationContext.stopService(Intent(applicationContext, CarAutomationService::class.java))
            }
        }
    }

    protected abstract fun bindTileState(tile: Tile, settings: ObdSettings)

    protected abstract suspend fun onToggleRequested(currentSettings: ObdSettings)

    companion object {
        fun requestAllTilesSync(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, AutoOpenAppsTileService::class.java))
                requestListeningState(context, ComponentName(context, ObdMonitoringTileService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}

/**
 * Quick Settings Tile 1: Enable / Disable Music (Spotify) & Maps (Waze) Auto-Open.
 */
class AutoOpenAppsTileService : BaseSettingTileService() {

    override fun bindTileState(tile: Tile, settings: ObdSettings) {
        tile.label = "Music & Maps"
        if (settings.isAutoOpenAppsEnabled) {
            tile.state = Tile.STATE_ACTIVE
            tile.subtitle = "Auto-Open On"
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.subtitle = "Off"
        }
    }

    override suspend fun onToggleRequested(currentSettings: ObdSettings) {
        val newEnabled = !currentSettings.isAutoOpenAppsEnabled
        AppLogger.log("QuickTile [Music & Maps]: Toggled to $newEnabled")
        repository.setAutoOpenAppsEnabled(newEnabled)
    }
}

/**
 * Quick Settings Tile 2: Enable / Disable OBD-II Connection & Scanning.
 */
class ObdMonitoringTileService : BaseSettingTileService() {

    override fun bindTileState(tile: Tile, settings: ObdSettings) {
        tile.label = "OBD-II Monitor"
        if (settings.isObdEnabled) {
            tile.state = Tile.STATE_ACTIVE
            tile.subtitle = if (settings.isPeriodicPollingEnabled) {
                "Every ${settings.effectiveIntervalDisplay}"
            } else {
                "Once per trip"
            }
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.subtitle = "Off"
        }
    }

    override suspend fun onToggleRequested(currentSettings: ObdSettings) {
        val newEnabled = !currentSettings.isObdEnabled
        AppLogger.log("QuickTile [OBD-II Monitor]: Toggled to $newEnabled")
        repository.setObdEnabled(newEnabled)
    }
}
