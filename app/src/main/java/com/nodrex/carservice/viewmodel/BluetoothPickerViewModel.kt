package com.nodrex.carservice.viewmodel

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.nodrex.carservice.data.CarDevicePreferences
import com.nodrex.carservice.data.ObdSettings
import com.nodrex.carservice.data.ObdSettingsRepository
import com.nodrex.carservice.obd.ObdCheckResult
import com.nodrex.carservice.obd.ObdManager
import com.nodrex.carservice.obd.ObdStatusTracker
import com.nodrex.carservice.services.CarAutomationService
import com.nodrex.carservice.util.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class BluetoothUiState(
    val bondedDevices: List<BluetoothDevice> = emptyList(),
    val connectedDevices: Set<String> = emptySet(), // Device addresses
    val targetDeviceAddresses: Set<String> = emptySet(),
    val obdSettings: ObdSettings = ObdSettings(),
    val isServiceRunning: Boolean = false,
    val isObdScanning: Boolean = false,
    val lastObdResult: ObdCheckResult? = null,
    val lastObdError: String? = null
)

@SuppressLint("MissingPermission")
class BluetoothPickerViewModel(
    private val context: Context,
    private val preferences: CarDevicePreferences,
    private val obdSettingsRepository: ObdSettingsRepository = ObdSettingsRepository(context)
) : ViewModel() {

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter = bluetoothManager.adapter
    private val obdManager = ObdManager(context)

    private val _bondedDevices = MutableStateFlow<List<BluetoothDevice>>(emptyList())
    private val _connectedDevices = MutableStateFlow<Set<String>>(emptySet())

    val uiState: StateFlow<BluetoothUiState> = combine(
        combine(_bondedDevices, _connectedDevices, preferences.targetDeviceAddresses) { bonded, connected, targets ->
            Triple(bonded, connected, targets)
        },
        obdSettingsRepository.settingsFlow,
        CarAutomationService.isRunningFlow,
        combine(ObdStatusTracker.isScanning, ObdStatusTracker.lastResult, ObdStatusTracker.lastError) { isScanning, lastResult, lastError ->
            Triple(isScanning, lastResult, lastError)
        }
    ) { (bonded, connected, targets), obdSettings, isServiceRunning, (isScanning, lastResult, lastError) ->
        BluetoothUiState(
            bondedDevices = bonded,
            connectedDevices = connected,
            targetDeviceAddresses = targets,
            obdSettings = obdSettings,
            isServiceRunning = isServiceRunning,
            isObdScanning = isScanning,
            lastObdResult = lastResult,
            lastObdError = lastError
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = BluetoothUiState()
    )

    fun hasRequiredRuntimePermissions(): Boolean {
        val hasBtConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val hasPostNotifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return hasBtConnect && hasPostNotifications
    }

    fun refreshDevices() {
        if (bluetoothAdapter == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            _bondedDevices.value = emptyList()
            return
        }

        _bondedDevices.value = try {
            bluetoothAdapter.bondedDevices?.toList() ?: emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }

        val connectedAddresses = mutableSetOf<String>()
        val profileListener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                try {
                    proxy.connectedDevices.forEach { device ->
                        connectedAddresses.add(device.address)
                    }
                    _connectedDevices.value = connectedAddresses.toSet()
                } catch (_: SecurityException) {
                } finally {
                    bluetoothAdapter.closeProfileProxy(profile, proxy)
                }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }

        bluetoothAdapter.getProfileProxy(context, profileListener, BluetoothProfile.A2DP)
        bluetoothAdapter.getProfileProxy(context, profileListener, BluetoothProfile.HEADSET)
    }

    fun runManualObdCheck() {
        if (ObdStatusTracker.isScanning.value) {
            AppLogger.log("ViewModel: Manual OBD scan ignored because a scan is already in progress")
            return
        }

        if (CarAutomationService.isRunning) {
            AppLogger.log("ViewModel: CarAutomationService is active -> sending ACTION_RUN_OBD_CHECK_NOW")
            CarAutomationService.triggerObdCheckNow(context)
        } else {
            viewModelScope.launch {
                val address = obdSettingsRepository.obdDeviceAddress.first()
                AppLogger.log(
                    "ViewModel: Running standalone manual OBD diagnostic check (configuredMac=${address ?: "Auto-detect"})..."
                )
                ObdStatusTracker.onScanStarted()
                val result = obdManager.runDiagnosticCheck(overrideMacAddress = address)
                result.fold(
                    onSuccess = { checkResult ->
                        AppLogger.log(
                            "ViewModel: Standalone manual OBD scan succeeded -> battery=${checkResult.batteryStatus}, " +
                                "allowedDtcs=${checkResult.allowedDtcs}, blockingDtcs=${checkResult.blockingDtcs}, evapCleared=${checkResult.evapCodesCleared}"
                        )
                        ObdStatusTracker.onScanSucceeded(checkResult)
                    },
                    onFailure = { error ->
                        AppLogger.log(
                            "ViewModel: Standalone manual OBD scan failed -> ${error::class.simpleName}: ${error.message}"
                        )
                        ObdStatusTracker.onScanFailed(error.message ?: "Adapter not connected")
                    }
                )
            }
        }
    }

    fun setAutoOpenAppsEnabled(enabled: Boolean) {
        AppLogger.log("ViewModel: User toggled Auto-open Spotify & Waze = $enabled")
        viewModelScope.launch {
            obdSettingsRepository.setAutoOpenAppsEnabled(enabled)
            checkStopServiceIfBothDisabled()
        }
    }

    fun setObdEnabled(enabled: Boolean) {
        AppLogger.log("ViewModel: User toggled OBD-II Monitoring = $enabled")
        viewModelScope.launch {
            obdSettingsRepository.setObdEnabled(enabled)
            checkStopServiceIfBothDisabled()
        }
    }

    fun setPeriodicPollingEnabled(enabled: Boolean) {
        AppLogger.log("ViewModel: User toggled Periodic OBD Polling = $enabled")
        viewModelScope.launch {
            obdSettingsRepository.setPeriodicPollingEnabled(enabled)
        }
    }

    private suspend fun checkStopServiceIfBothDisabled() {
        val current = obdSettingsRepository.settingsFlow.first()
        if (!current.isAnyFeatureEnabled && CarAutomationService.isRunning) {
            AppLogger.log("ViewModel: Both Music/Maps and OBD are OFF -> stopping CarAutomationService")
            context.stopService(Intent(context, CarAutomationService::class.java))
        }
    }

    fun setPollingIntervalMinutes(minutes: Int) {
        AppLogger.log("ViewModel: User selected OBD polling preset = ${minutes}m")
        viewModelScope.launch {
            obdSettingsRepository.setPollingIntervalMinutes(minutes)
        }
    }

    fun setCustomPollingIntervalSeconds(seconds: Int?) {
        AppLogger.log("ViewModel: User set custom OBD polling interval = ${seconds?.let { "${it}s" } ?: "none"}")
        viewModelScope.launch {
            obdSettingsRepository.setCustomPollingIntervalSeconds(seconds)
        }
    }

    fun setAutoUnlockEnabled(enabled: Boolean) {
        AppLogger.log("ViewModel: User toggled Auto-PIN Unlock = $enabled")
        viewModelScope.launch {
            obdSettingsRepository.setAutoUnlockEnabled(enabled)
        }
    }

    fun setSavedPin(pin: String) {
        AppLogger.log("ViewModel: User updated saved unlock PIN (length=${pin.trim().length})")
        viewModelScope.launch {
            obdSettingsRepository.setSavedPin(pin)
        }
    }

    fun setAutoMediaVolumeEnabled(enabled: Boolean) {
        AppLogger.log("ViewModel: User toggled Auto Media Volume = $enabled")
        viewModelScope.launch {
            obdSettingsRepository.setAutoMediaVolumeEnabled(enabled)
        }
    }

    fun setAutoMediaVolumePercent(percent: Int) {
        AppLogger.log("ViewModel: User set Auto Media Volume target = $percent%")
        viewModelScope.launch {
            obdSettingsRepository.setAutoMediaVolumePercent(percent)
        }
    }

    fun associateCompanionDevice(
        address: String,
        name: String?,
        onIntentSender: (android.content.IntentSender) -> Unit
    ) {
        AppLogger.log("ViewModel: Requesting CDM for $address")
        val cdm = context.getSystemService(Context.COMPANION_DEVICE_SERVICE) as android.companion.CompanionDeviceManager

        val existingAssociation = cdm.myAssociations.find { it.deviceMacAddress?.toString()?.uppercase() == address.uppercase() }
        if (existingAssociation != null) {
            cdm.startObservingDevicePresence(existingAssociation.deviceMacAddress.toString())
            toggleTargetDevice(address, name)
            return
        }

        val deviceFilter = android.companion.BluetoothDeviceFilter.Builder()
            .setAddress(address)
            .build()

        val request = android.companion.AssociationRequest.Builder()
            .addDeviceFilter(deviceFilter)
            .setSingleDevice(true)
            .build()

        cdm.associate(request, context.mainExecutor, object : android.companion.CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: android.content.IntentSender) {
                onIntentSender(intentSender)
            }

            override fun onAssociationCreated(associationInfo: android.companion.AssociationInfo) {
                AppLogger.log("ViewModel: CDM Association Created!")
                cdm.startObservingDevicePresence(associationInfo.deviceMacAddress.toString())
                toggleTargetDevice(address, name)
            }

            override fun onFailure(error: CharSequence?) {
                AppLogger.log("ViewModel: CDM Association Failed: $error")
                toggleTargetDevice(address, name)
            }
        })
    }

    fun handleAssociationResult(address: String, name: String?) {
        AppLogger.log("ViewModel: Requesting CDM for $address")
        val cdm = context.getSystemService(Context.COMPANION_DEVICE_SERVICE) as android.companion.CompanionDeviceManager
        val existingAssociation = cdm.myAssociations.find { it.deviceMacAddress?.toString()?.uppercase() == address.uppercase() }
        if (existingAssociation != null) {
            cdm.startObservingDevicePresence(existingAssociation.deviceMacAddress.toString())
        }
        toggleTargetDevice(address, name)
    }

    fun toggleTargetDevice(address: String, name: String?) {
        viewModelScope.launch {
            preferences.toggleTargetDevice(address, name)
        }
    }

    fun toggleServiceStartStop() {
        val serviceIntent = Intent(context, CarAutomationService::class.java)
        if (CarAutomationService.isRunning) {
            AppLogger.log("ViewModel: User pressed Stop Service")
            context.stopService(serviceIntent)
        } else {
            viewModelScope.launch {
                val current = obdSettingsRepository.settingsFlow.first()
                if (!current.isAnyFeatureEnabled) {
                    obdSettingsRepository.setAutoOpenAppsEnabled(true)
                    obdSettingsRepository.setObdEnabled(true)
                }
                AppLogger.log("ViewModel: User pressed Start Service")
                ContextCompat.startForegroundService(context, serviceIntent)
            }
        }
    }
}

class BluetoothPickerViewModelFactory(
    private val context: Context,
    private val preferences: CarDevicePreferences,
    private val obdSettingsRepository: ObdSettingsRepository = ObdSettingsRepository(context)
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(BluetoothPickerViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return BluetoothPickerViewModel(context, preferences, obdSettingsRepository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
