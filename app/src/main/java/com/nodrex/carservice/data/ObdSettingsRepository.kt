package com.nodrex.carservice.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nodrex.carservice.services.BaseSettingTileService
import com.nodrex.carservice.widget.CarControlsWidgetProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class ObdSettings(
    val isAutoOpenAppsEnabled: Boolean = ObdSettingsRepository.DEFAULT_IS_AUTO_OPEN_APPS_ENABLED,
    val isObdEnabled: Boolean = ObdSettingsRepository.DEFAULT_IS_OBD_ENABLED,
    val isPeriodicPollingEnabled: Boolean = ObdSettingsRepository.DEFAULT_IS_PERIODIC_POLLING_ENABLED,
    val pollingIntervalMinutes: Int = ObdSettingsRepository.DEFAULT_POLLING_INTERVAL_MINUTES,
    val customPollingIntervalSeconds: Int? = ObdSettingsRepository.DEFAULT_CUSTOM_POLLING_INTERVAL_SECONDS,
    val obdDeviceAddress: String? = ObdSettingsRepository.DEFAULT_OBD_DEVICE_ADDRESS,
    val isAutoUnlockEnabled: Boolean = ObdSettingsRepository.DEFAULT_IS_AUTO_UNLOCK_ENABLED,
    val savedPin: String = ObdSettingsRepository.DEFAULT_SAVED_PIN,
    val isAutoMediaVolumeEnabled: Boolean = ObdSettingsRepository.DEFAULT_IS_AUTO_MEDIA_VOLUME_ENABLED,
    val autoMediaVolumePercent: Int = ObdSettingsRepository.DEFAULT_AUTO_MEDIA_VOLUME_PERCENT
) {
    /**
     * The service is active as long as at least one of Auto-Open Apps or OBD Monitoring is enabled.
     * If both are turned OFF, the service does nothing.
     */
    val isAnyFeatureEnabled: Boolean
        get() = isAutoOpenAppsEnabled || isObdEnabled

    /**
     * Effective polling interval in milliseconds: uses [customPollingIntervalSeconds] if set (> 0),
     * otherwise falls back to [pollingIntervalMinutes] converted to milliseconds.
     */
    val effectivePollingIntervalMs: Long
        get() = if (customPollingIntervalSeconds != null && customPollingIntervalSeconds > 0) {
            customPollingIntervalSeconds * 1_000L
        } else {
            pollingIntervalMinutes.coerceAtLeast(1) * 60_000L
        }

    val effectiveIntervalDisplay: String
        get() = if (customPollingIntervalSeconds != null && customPollingIntervalSeconds > 0) {
            "${customPollingIntervalSeconds}s"
        } else {
            "${pollingIntervalMinutes} min"
        }

    val effectiveModeDisplay: String
        get() = if (isPeriodicPollingEnabled) effectiveIntervalDisplay else "Once"
}

class ObdSettingsRepository(private val context: Context) {

    companion object {
        const val DEFAULT_IS_AUTO_OPEN_APPS_ENABLED: Boolean = true
        const val DEFAULT_IS_OBD_ENABLED: Boolean = true
        const val DEFAULT_IS_PERIODIC_POLLING_ENABLED: Boolean = true
        const val DEFAULT_POLLING_INTERVAL_MINUTES: Int = 5
        val DEFAULT_CUSTOM_POLLING_INTERVAL_SECONDS: Int? = null
        val DEFAULT_OBD_DEVICE_ADDRESS: String? = null
        const val DEFAULT_IS_AUTO_UNLOCK_ENABLED: Boolean = false
        const val DEFAULT_SAVED_PIN: String = ""
        const val DEFAULT_IS_AUTO_MEDIA_VOLUME_ENABLED: Boolean = true
        const val DEFAULT_AUTO_MEDIA_VOLUME_PERCENT: Int = 90

        private val IS_AUTO_OPEN_APPS_ENABLED = booleanPreferencesKey("is_auto_open_apps_enabled")
        private val IS_OBD_ENABLED = booleanPreferencesKey("is_obd_enabled")
        private val IS_PERIODIC_POLLING_ENABLED = booleanPreferencesKey("is_periodic_polling_enabled")
        private val POLLING_INTERVAL_MINUTES = intPreferencesKey("obd_polling_interval_minutes")
        private val CUSTOM_POLLING_INTERVAL_SECONDS = intPreferencesKey("obd_custom_polling_interval_seconds")
        private val OBD_DEVICE_ADDRESS = stringPreferencesKey("obd_device_address")
        private val IS_AUTO_UNLOCK_ENABLED = booleanPreferencesKey("is_auto_unlock_enabled")
        private val SAVED_UNLOCK_PIN = stringPreferencesKey("saved_unlock_pin")
        private val IS_AUTO_MEDIA_VOLUME_ENABLED = booleanPreferencesKey("is_auto_media_volume_enabled")
        private val AUTO_MEDIA_VOLUME_PERCENT = intPreferencesKey("auto_media_volume_percent")
    }

    val isAutoOpenAppsEnabled: Flow<Boolean> = context.dataStore.data
        .map { preferences ->
            preferences[IS_AUTO_OPEN_APPS_ENABLED] ?: DEFAULT_IS_AUTO_OPEN_APPS_ENABLED
        }

    val isObdEnabled: Flow<Boolean> = context.dataStore.data
        .map { preferences ->
            preferences[IS_OBD_ENABLED] ?: DEFAULT_IS_OBD_ENABLED
        }

    val isPeriodicPollingEnabled: Flow<Boolean> = context.dataStore.data
        .map { preferences ->
            preferences[IS_PERIODIC_POLLING_ENABLED] ?: DEFAULT_IS_PERIODIC_POLLING_ENABLED
        }

    val pollingIntervalMinutes: Flow<Int> = context.dataStore.data
        .map { preferences ->
            (preferences[POLLING_INTERVAL_MINUTES] ?: DEFAULT_POLLING_INTERVAL_MINUTES).coerceAtLeast(1)
        }

    val customPollingIntervalSeconds: Flow<Int?> = context.dataStore.data
        .map { preferences ->
            preferences[CUSTOM_POLLING_INTERVAL_SECONDS]?.takeIf { it > 0 }
        }

    val obdDeviceAddress: Flow<String?> = context.dataStore.data
        .map { preferences ->
            preferences[OBD_DEVICE_ADDRESS]?.takeIf { it.isNotBlank() } ?: DEFAULT_OBD_DEVICE_ADDRESS
        }

    val isAutoUnlockEnabled: Flow<Boolean> = context.dataStore.data
        .map { preferences ->
            preferences[IS_AUTO_UNLOCK_ENABLED] ?: DEFAULT_IS_AUTO_UNLOCK_ENABLED
        }

    val savedPin: Flow<String> = context.dataStore.data
        .map { preferences ->
            preferences[SAVED_UNLOCK_PIN] ?: DEFAULT_SAVED_PIN
        }

    val settingsFlow: Flow<ObdSettings> = context.dataStore.data
        .map { preferences ->
            ObdSettings(
                isAutoOpenAppsEnabled = preferences[IS_AUTO_OPEN_APPS_ENABLED] ?: DEFAULT_IS_AUTO_OPEN_APPS_ENABLED,
                isObdEnabled = preferences[IS_OBD_ENABLED] ?: DEFAULT_IS_OBD_ENABLED,
                isPeriodicPollingEnabled = preferences[IS_PERIODIC_POLLING_ENABLED] ?: DEFAULT_IS_PERIODIC_POLLING_ENABLED,
                pollingIntervalMinutes = (preferences[POLLING_INTERVAL_MINUTES] ?: DEFAULT_POLLING_INTERVAL_MINUTES).coerceAtLeast(1),
                customPollingIntervalSeconds = preferences[CUSTOM_POLLING_INTERVAL_SECONDS]?.takeIf { it > 0 },
                obdDeviceAddress = preferences[OBD_DEVICE_ADDRESS]?.takeIf { it.isNotBlank() } ?: DEFAULT_OBD_DEVICE_ADDRESS,
                isAutoUnlockEnabled = preferences[IS_AUTO_UNLOCK_ENABLED] ?: DEFAULT_IS_AUTO_UNLOCK_ENABLED,
                savedPin = preferences[SAVED_UNLOCK_PIN] ?: DEFAULT_SAVED_PIN,
                isAutoMediaVolumeEnabled = preferences[IS_AUTO_MEDIA_VOLUME_ENABLED] ?: DEFAULT_IS_AUTO_MEDIA_VOLUME_ENABLED,
                autoMediaVolumePercent = (preferences[AUTO_MEDIA_VOLUME_PERCENT] ?: DEFAULT_AUTO_MEDIA_VOLUME_PERCENT).coerceIn(10, 100)
            )
        }

    suspend fun setAutoOpenAppsEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[IS_AUTO_OPEN_APPS_ENABLED] = enabled
        }
        notifyExternalSurfaces()
    }

    suspend fun setObdEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[IS_OBD_ENABLED] = enabled
        }
        notifyExternalSurfaces()
    }

    suspend fun setPeriodicPollingEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[IS_PERIODIC_POLLING_ENABLED] = enabled
        }
        notifyExternalSurfaces()
    }

    suspend fun setPollingIntervalMinutes(minutes: Int) {
        context.dataStore.edit { preferences ->
            preferences[POLLING_INTERVAL_MINUTES] = minutes.coerceAtLeast(1)
            preferences.remove(CUSTOM_POLLING_INTERVAL_SECONDS)
        }
        notifyExternalSurfaces()
    }

    suspend fun setCustomPollingIntervalSeconds(seconds: Int?) {
        context.dataStore.edit { preferences ->
            if (seconds == null || seconds <= 0) {
                preferences.remove(CUSTOM_POLLING_INTERVAL_SECONDS)
            } else {
                preferences[CUSTOM_POLLING_INTERVAL_SECONDS] = seconds
            }
        }
        notifyExternalSurfaces()
    }

    suspend fun setObdDeviceAddress(address: String?) {
        context.dataStore.edit { preferences ->
            if (address.isNullOrBlank()) {
                preferences.remove(OBD_DEVICE_ADDRESS)
            } else {
                preferences[OBD_DEVICE_ADDRESS] = address.trim()
            }
        }
    }

    suspend fun setAutoUnlockEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[IS_AUTO_UNLOCK_ENABLED] = enabled
        }
    }

    suspend fun setSavedPin(pin: String) {
        context.dataStore.edit { preferences ->
            preferences[SAVED_UNLOCK_PIN] = pin.trim()
        }
    }

    suspend fun setAutoMediaVolumeEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[IS_AUTO_MEDIA_VOLUME_ENABLED] = enabled
        }
    }

    suspend fun setAutoMediaVolumePercent(percent: Int) {
        context.dataStore.edit { preferences ->
            preferences[AUTO_MEDIA_VOLUME_PERCENT] = percent.coerceIn(10, 100)
        }
    }

    private suspend fun notifyExternalSurfaces() {
        BaseSettingTileService.requestAllTilesSync(context)
        CarControlsWidgetProvider.updateAllWidgets(context)
    }
}
