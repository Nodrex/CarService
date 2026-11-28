package com.nodrex.carservice.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class ObdSettings(
    val isServiceEnabled: Boolean = ObdSettingsRepository.DEFAULT_IS_SERVICE_ENABLED,
    val isAutoOpenAppsEnabled: Boolean = ObdSettingsRepository.DEFAULT_IS_AUTO_OPEN_APPS_ENABLED,
    val isObdEnabled: Boolean = ObdSettingsRepository.DEFAULT_IS_OBD_ENABLED,
    val pollingIntervalMinutes: Int = ObdSettingsRepository.DEFAULT_POLLING_INTERVAL_MINUTES,
    val customPollingIntervalSeconds: Int? = ObdSettingsRepository.DEFAULT_CUSTOM_POLLING_INTERVAL_SECONDS,
    val obdDeviceAddress: String? = ObdSettingsRepository.DEFAULT_OBD_DEVICE_ADDRESS
) {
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
}

class ObdSettingsRepository(private val context: Context) {

    companion object {
        const val DEFAULT_IS_SERVICE_ENABLED: Boolean = true
        const val DEFAULT_IS_AUTO_OPEN_APPS_ENABLED: Boolean = true
        const val DEFAULT_IS_OBD_ENABLED: Boolean = true
        const val DEFAULT_POLLING_INTERVAL_MINUTES: Int = 5
        val DEFAULT_CUSTOM_POLLING_INTERVAL_SECONDS: Int? = null
        val DEFAULT_OBD_DEVICE_ADDRESS: String? = null

        private val IS_SERVICE_ENABLED = booleanPreferencesKey("is_car_service_enabled")
        private val IS_AUTO_OPEN_APPS_ENABLED = booleanPreferencesKey("is_auto_open_apps_enabled")
        private val IS_OBD_ENABLED = booleanPreferencesKey("is_obd_enabled")
        private val POLLING_INTERVAL_MINUTES = intPreferencesKey("obd_polling_interval_minutes")
        private val CUSTOM_POLLING_INTERVAL_SECONDS = intPreferencesKey("obd_custom_polling_interval_seconds")
        private val OBD_DEVICE_ADDRESS = stringPreferencesKey("obd_device_address")
    }

    val isServiceEnabled: Flow<Boolean> = context.dataStore.data
        .map { preferences ->
            preferences[IS_SERVICE_ENABLED] ?: DEFAULT_IS_SERVICE_ENABLED
        }

    val isAutoOpenAppsEnabled: Flow<Boolean> = context.dataStore.data
        .map { preferences ->
            preferences[IS_AUTO_OPEN_APPS_ENABLED] ?: DEFAULT_IS_AUTO_OPEN_APPS_ENABLED
        }

    val isObdEnabled: Flow<Boolean> = context.dataStore.data
        .map { preferences ->
            preferences[IS_OBD_ENABLED] ?: DEFAULT_IS_OBD_ENABLED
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

    val settingsFlow: Flow<ObdSettings> = context.dataStore.data
        .map { preferences ->
            ObdSettings(
                isServiceEnabled = preferences[IS_SERVICE_ENABLED] ?: DEFAULT_IS_SERVICE_ENABLED,
                isAutoOpenAppsEnabled = preferences[IS_AUTO_OPEN_APPS_ENABLED] ?: DEFAULT_IS_AUTO_OPEN_APPS_ENABLED,
                isObdEnabled = preferences[IS_OBD_ENABLED] ?: DEFAULT_IS_OBD_ENABLED,
                pollingIntervalMinutes = (preferences[POLLING_INTERVAL_MINUTES] ?: DEFAULT_POLLING_INTERVAL_MINUTES).coerceAtLeast(1),
                customPollingIntervalSeconds = preferences[CUSTOM_POLLING_INTERVAL_SECONDS]?.takeIf { it > 0 },
                obdDeviceAddress = preferences[OBD_DEVICE_ADDRESS]?.takeIf { it.isNotBlank() } ?: DEFAULT_OBD_DEVICE_ADDRESS
            )
        }

    suspend fun setServiceEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[IS_SERVICE_ENABLED] = enabled
        }
    }

    suspend fun setAutoOpenAppsEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[IS_AUTO_OPEN_APPS_ENABLED] = enabled
        }
    }

    suspend fun setObdEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[IS_OBD_ENABLED] = enabled
        }
    }

    suspend fun setPollingIntervalMinutes(minutes: Int) {
        context.dataStore.edit { preferences ->
            preferences[POLLING_INTERVAL_MINUTES] = minutes.coerceAtLeast(1)
            preferences.remove(CUSTOM_POLLING_INTERVAL_SECONDS)
        }
    }

    suspend fun setCustomPollingIntervalSeconds(seconds: Int?) {
        context.dataStore.edit { preferences ->
            if (seconds == null || seconds <= 0) {
                preferences.remove(CUSTOM_POLLING_INTERVAL_SECONDS)
            } else {
                preferences[CUSTOM_POLLING_INTERVAL_SECONDS] = seconds
            }
        }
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
}
