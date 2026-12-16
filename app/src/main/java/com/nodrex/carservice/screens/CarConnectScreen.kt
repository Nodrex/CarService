package com.nodrex.carservice.screens

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nodrex.carservice.data.ObdSettings
import com.nodrex.carservice.obd.BatteryHealthLevel
import com.nodrex.carservice.obd.ObdCheckResult
import com.nodrex.carservice.services.CarUnlockAccessibilityService
import com.nodrex.carservice.util.AppLogger
import com.nodrex.carservice.viewmodel.BluetoothPickerViewModel
import java.util.Locale

private val ObdHealthyGreen = Color(0xFF2E7D32)
private val ObdWarningYellow = Color(0xFFF9A825)
private val ObdLowRed = Color(0xFFC62828)
private val ObdCriticalRed = Color(0xFFFF1744)

@SuppressLint("MissingPermission")
@Composable
fun CarConnectScreen(viewModel: BluetoothPickerViewModel) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var pendingAssociationAddress by remember { mutableStateOf<String?>(null) }
    var pendingAssociationName by remember { mutableStateOf<String?>(null) }

    var showLogs by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showPermissionPrompt by remember { mutableStateOf(false) }
    var pendingActionAfterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }

    val runtimePermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (hasObdRuntimePermissions(context)) {
            showPermissionPrompt = false
            viewModel.refreshDevices()
            pendingActionAfterPermission?.invoke()
            pendingActionAfterPermission = null
        } else {
            showPermissionPrompt = true
        }
    }

    val ensurePermissionsThen: (() -> Unit) -> Unit = { action ->
        if (hasObdRuntimePermissions(context)) {
            action()
        } else {
            pendingActionAfterPermission = action
            showPermissionPrompt = true
        }
    }

    val cdmLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            pendingAssociationAddress?.let { address ->
                viewModel.handleAssociationResult(address, pendingAssociationName)
            }
        }
        pendingAssociationAddress = null
        pendingAssociationName = null
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (hasObdRuntimePermissions(context)) {
                    viewModel.refreshDevices()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text(
            text = "Configured Vehicles",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 16.dp)
        )

        LazyColumn(
            modifier = Modifier.weight(1f)
        ) {
            // Configured Vehicles Section
            item {
                if (uiState.targetDeviceAddresses.isEmpty()) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Text(
                            text = "No vehicle configured yet. Select a device below.",
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                } else {
                    val selectedDevices = uiState.bondedDevices.filter {
                        uiState.targetDeviceAddresses.contains(it.address)
                    }

                    selectedDevices.forEach { device ->
                        val isConnected = uiState.connectedDevices.contains(device.address)
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 12.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isConnected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                }
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        text = device.name ?: "Unknown Device",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = device.address,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }

                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = if (isConnected) MaterialTheme.colorScheme.primary else Color.Gray
                                ) {
                                    Text(
                                        text = if (isConnected) "Connected" else "Idle",
                                        color = if (isConnected) MaterialTheme.colorScheme.onPrimary else Color.White,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Manual OBD Check Section
            item {
                ManualObdCheckCard(
                    isScanning = uiState.isObdScanning,
                    lastResult = uiState.lastObdResult,
                    lastError = uiState.lastObdError,
                    onRunCheckClick = {
                        ensurePermissionsThen {
                            viewModel.runManualObdCheck()
                        }
                    }
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Paired Devices Header
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Paired Devices",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (!hasObdRuntimePermissions(context)) {
                        TextButton(
                            onClick = {
                                ensurePermissionsThen {
                                    viewModel.refreshDevices()
                                }
                            }
                        ) {
                            Text("Grant Permission")
                        }
                    }
                }
            }

            items(uiState.bondedDevices) { device ->
                val isSelected = uiState.targetDeviceAddresses.contains(device.address)
                val isConnected = uiState.connectedDevices.contains(device.address)

                ListItem(
                    headlineContent = { Text(device.name ?: "Unknown Device") },
                    supportingContent = { Text(device.address) },
                    trailingContent = {
                        Switch(
                            checked = isSelected,
                            onCheckedChange = { isChecking ->
                                ensurePermissionsThen {
                                    if (isChecking) {
                                        pendingAssociationAddress = device.address
                                        pendingAssociationName = device.name
                                        viewModel.associateCompanionDevice(device.address, device.name) { intentSender ->
                                            cdmLauncher.launch(
                                                IntentSenderRequest.Builder(intentSender).build()
                                            )
                                        }
                                    } else {
                                        viewModel.toggleTargetDevice(device.address, device.name)
                                    }
                                }
                            }
                        )
                    },
                    colors = ListItemDefaults.colors(
                        containerColor = if (isConnected) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                        } else {
                            Color.Transparent
                        }
                    )
                )
                HorizontalDivider()
            }

            item {
                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = "App Features",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                FeatureItem(
                    icon = "🎵",
                    title = "Auto-play Spotify",
                    description = "Resumes your music playback the moment you connect."
                )
                FeatureItem(
                    icon = "🗺️",
                    title = "Launch Navigation",
                    description = "Automatically opens Waze for easy routing."
                )
                FeatureItem(
                    icon = "📱",
                    title = "Wake Screen",
                    description = "Turns on the display so you don't have to unlock your phone."
                )
                FeatureItem(
                    icon = "🔊",
                    title = "Auto Media Volume",
                    description = "Automatically bumps Bluetooth media volume (90–100%) when your car connects."
                )
                FeatureItem(
                    icon = "🔋",
                    title = "OBD-II Battery & EVAP Monitor",
                    description = "Monitors 12V battery health and auto-clears EVAP DTCs via ELM327."
                )
                Spacer(modifier = Modifier.height(24.dp))
            }
        }

        // Bottom Action Bar with Start/Stop Service, View Logs, and Settings Button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = {
                    ensurePermissionsThen {
                        viewModel.toggleServiceStartStop()
                    }
                },
                colors = if (uiState.isServiceRunning) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier.weight(1f)
            ) {
                Text(if (uiState.isServiceRunning) "Stop Service" else "Start Service")
            }
            OutlinedButton(
                onClick = { showLogs = true },
                modifier = Modifier.weight(1f)
            ) {
                Text("View Logs")
            }
            IconButton(
                onClick = {
                    ensurePermissionsThen {
                        showSettings = true
                    }
                }
            ) {
                Icon(
                    imageVector = rememberSettingsIcon(),
                    contentDescription = "Settings"
                )
            }
        }

        if (showLogs) {
            LogBottomSheet(onDismiss = { showLogs = false })
        }

        if (showSettings) {
            ObdSettingsBottomSheet(
                settings = uiState.obdSettings,
                onAutoOpenAppsChange = { viewModel.setAutoOpenAppsEnabled(it) },
                onObdEnabledChange = { viewModel.setObdEnabled(it) },
                onPeriodicPollingEnabledChange = { viewModel.setPeriodicPollingEnabled(it) },
                onPollingIntervalMinutesChange = { viewModel.setPollingIntervalMinutes(it) },
                onCustomPollingIntervalSecondsChange = { viewModel.setCustomPollingIntervalSeconds(it) },
                onAutoMediaVolumeEnabledChange = { viewModel.setAutoMediaVolumeEnabled(it) },
                onAutoMediaVolumePercentChange = { viewModel.setAutoMediaVolumePercent(it) },
                onAutoUnlockEnabledChange = { viewModel.setAutoUnlockEnabled(it) },
                onSavedPinChange = { viewModel.setSavedPin(it) },
                onDismiss = { showSettings = false }
            )
        }

        if (showPermissionPrompt) {
            MissingPermissionsDialog(
                onRequestPermissions = {
                    showPermissionPrompt = false
                    runtimePermissionsLauncher.launch(requiredObdPermissions())
                },
                onDismiss = {
                    showPermissionPrompt = false
                    pendingActionAfterPermission = null
                }
            )
        }
    }
}

@Composable
fun ManualObdCheckCard(
    isScanning: Boolean,
    lastResult: ObdCheckResult?,
    lastError: String?,
    onRunCheckClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Text(
                text = "OBD-II Diagnostics",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "12V Battery Health & EVAP DTC Check",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(12.dp))

            Button(
                onClick = onRunCheckClick,
                enabled = !isScanning,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isScanning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text("Scanning OBD-II Adapter...")
                } else {
                    Text("Check Engine & Battery Now")
                }
            }

            if (lastError != null || lastResult != null) {
                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(modifier = Modifier.height(12.dp))

                // Battery Voltage & Estimated % Row
                val battery = lastResult?.batteryStatus
                if (battery != null) {
                    val healthColor = when (battery.healthLevel) {
                        BatteryHealthLevel.HEALTHY_GREEN -> ObdHealthyGreen
                        BatteryHealthLevel.WARNING_YELLOW -> ObdWarningYellow
                        BatteryHealthLevel.LOW_RED -> ObdLowRed
                        BatteryHealthLevel.CRITICAL_FLASHING_RED -> ObdCriticalRed
                    }
                    val formattedVoltage = String.format(Locale.US, "%.1fV", battery.voltage)
                    val chargingTag = if (battery.isCharging) " • Charging" else ""

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Battery Status",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = healthColor.copy(alpha = 0.2f),
                            border = BorderStroke(1.dp, healthColor)
                        ) {
                            Text(
                                text = "$formattedVoltage (${battery.estimatedPercent}%)$chargingTag",
                                color = healthColor,
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }

                // EVAP Status Row
                val evapText = formatEvapStatusText(lastResult, lastError)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "EVAP Status",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = evapText,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (lastError != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                }

                // Blocking DTC Explicit Red Warning Banner
                if (lastResult?.hasBlockingDtcs == true) {
                    Spacer(modifier = Modifier.height(10.dp))
                    val blockingBannerText = formatBlockingDtcReason(lastResult)
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.small,
                        color = ObdCriticalRed.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, ObdCriticalRed)
                    ) {
                        Text(
                            text = blockingBannerText,
                            color = ObdCriticalRed,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun formatBlockingDtcReason(result: ObdCheckResult): String {
    val blockingText = result.blockingDtcs.joinToString(", ")
    return if (result.allowedDtcs.isEmpty()) {
        "Not cleared — unexpected code(s) found: $blockingText"
    } else {
        "Found: ${result.allDtcs.joinToString(", ")} — Not cleared because $blockingText is not in the auto-clear list"
    }
}

private fun formatEvapStatusText(result: ObdCheckResult?, errorMessage: String?): String {
    if (errorMessage != null) {
        return "Adapter not connected"
    }
    if (result == null) {
        return "Not scanned yet"
    }

    val allowed = result.allowedDtcs
    return when {
        result.evapCodesCleared && allowed.isNotEmpty() -> "Cleared EVAP: ${allowed.joinToString(", ")}"
        result.evapCodesCleared -> "Cleared EVAP"
        result.hasBlockingDtcs && allowed.isNotEmpty() -> "Not cleared (${allowed.joinToString(", ")} + blocking)"
        result.hasBlockingDtcs -> "Not cleared (blocking DTC)"
        allowed.isNotEmpty() -> "EVAP detected: ${allowed.joinToString(", ")}"
        else -> "No EVAP issues"
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ObdSettingsBottomSheet(
    settings: ObdSettings,
    onAutoOpenAppsChange: (Boolean) -> Unit,
    onObdEnabledChange: (Boolean) -> Unit,
    onPeriodicPollingEnabledChange: (Boolean) -> Unit,
    onPollingIntervalMinutesChange: (Int) -> Unit,
    onCustomPollingIntervalSecondsChange: (Int?) -> Unit,
    onAutoMediaVolumeEnabledChange: (Boolean) -> Unit,
    onAutoMediaVolumePercentChange: (Int) -> Unit,
    onAutoUnlockEnabledChange: (Boolean) -> Unit,
    onSavedPinChange: (String) -> Unit,
    onDismiss: () -> Unit
) {
    // Only 2, 3, or 5 minutes presets as requested
    val intervalOptions = listOf(2, 3, 5)
    var customSecondsInput by remember(settings.customPollingIntervalSeconds) {
        mutableStateOf(settings.customPollingIntervalSeconds?.toString() ?: "")
    }
    var pinInput by remember(settings.savedPin) {
        mutableStateOf(settings.savedPin)
    }
    var showPinPlainText by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp)
        ) {
            Text(
                text = "Service & OBD-II Settings",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Turn off both toggles below to completely disable the car service.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(16.dp))

            // 1. Auto-open Spotify & Waze Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-Open Spotify & Waze",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Automatically wake screen, play Spotify, and launch Waze when your car connects.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = settings.isAutoOpenAppsEnabled,
                    onCheckedChange = onAutoOpenAppsChange
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))

            // 2. OBD Auto-Check Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Enable OBD-II Monitoring",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Automatically check 12V battery and EVAP codes while connected to your vehicle.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = settings.isObdEnabled,
                    onCheckedChange = onObdEnabledChange
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))

            // 3. Periodic Interval Check Toggle & Polling Interval Control (2, 3, or 5 minutes + manual seconds input)
            val obdMasterEnabled = settings.isObdEnabled
            val periodicToggleAlpha = if (obdMasterEnabled) 1f else 0.45f

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(periodicToggleAlpha),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Periodic Interval Check",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "When off, checks 12V battery and clears EVAP codes only once after connecting to car Bluetooth, then stops.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = settings.isPeriodicPollingEnabled,
                    onCheckedChange = onPeriodicPollingEnabledChange,
                    enabled = obdMasterEnabled
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            val pollingControlsEnabled = settings.isObdEnabled && settings.isPeriodicPollingEnabled
            val pollingAlpha = if (pollingControlsEnabled) 1f else 0.45f

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(pollingAlpha)
            ) {
                Text(
                    text = if (settings.isPeriodicPollingEnabled) {
                        "Polling Interval: ${settings.effectiveIntervalDisplay}"
                    } else {
                        "Polling Interval: Once per connection"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Select 2, 3, or 5 minutes, or enter a custom interval in seconds.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(10.dp))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    intervalOptions.forEach { minutes ->
                        val isSelected = settings.customPollingIntervalSeconds == null &&
                            settings.pollingIntervalMinutes == minutes
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                customSecondsInput = ""
                                onPollingIntervalMinutesChange(minutes)
                            },
                            enabled = pollingControlsEnabled,
                            label = { Text("$minutes min") }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = customSecondsInput,
                    onValueChange = { raw ->
                        val digitsOnly = raw.filter { it.isDigit() }
                        customSecondsInput = digitsOnly
                        val parsedSeconds = digitsOnly.toIntOrNull()
                        if (parsedSeconds != null && parsedSeconds > 0) {
                            onCustomPollingIntervalSecondsChange(parsedSeconds)
                        } else if (digitsOnly.isEmpty()) {
                            onCustomPollingIntervalSecondsChange(null)
                        }
                    },
                    enabled = pollingControlsEnabled,
                    singleLine = true,
                    label = { Text("Custom Interval (seconds)") },
                    placeholder = { Text("e.g. 30") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))

            // 4. Auto Bluetooth Media Volume Toggle & Target Level (50%..100%)
            val volumePresets = listOf(80, 90, 95, 100)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto Media Volume",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Automatically set Bluetooth media volume to ${settings.autoMediaVolumePercent}% when your car connects.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = settings.isAutoMediaVolumeEnabled,
                    onCheckedChange = onAutoMediaVolumeEnabledChange
                )
            }

            if (settings.isAutoMediaVolumeEnabled) {
                Spacer(modifier = Modifier.height(10.dp))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    volumePresets.forEach { preset ->
                        FilterChip(
                            selected = settings.autoMediaVolumePercent == preset,
                            onClick = { onAutoMediaVolumePercentChange(preset) },
                            label = { Text("$preset%") }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Slider(
                    value = settings.autoMediaVolumePercent.toFloat(),
                    onValueChange = { value ->
                        val snapped = ((value / 5f).toInt() * 5).coerceIn(50, 100)
                        if (snapped != settings.autoMediaVolumePercent) {
                            onAutoMediaVolumePercentChange(snapped)
                        }
                    },
                    valueRange = 50f..100f,
                    steps = 9,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))

            // 5. Auto-PIN Unlock Toggle & PIN Input (saved in DataStore preferences)
            val context = LocalContext.current
            val isAccessibilityEnabled = CarUnlockAccessibilityService.isAccessibilityServiceEnabled(context)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-Unlock Lock Screen",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Automatically enter your PIN to unlock the screen when connecting to your car.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = settings.isAutoUnlockEnabled,
                    onCheckedChange = onAutoUnlockEnabledChange
                )
            }

            if (settings.isAutoUnlockEnabled) {
                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { raw ->
                        val digitsOnly = raw.filter { it.isDigit() }
                        pinInput = digitsOnly
                        onSavedPinChange(digitsOnly)
                    },
                    singleLine = true,
                    label = { Text("Lock Screen PIN") },
                    placeholder = { Text("Enter your PIN") },
                    visualTransformation = if (showPinPlainText) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        TextButton(onClick = { showPinPlainText = !showPinPlainText }) {
                            Text(if (showPinPlainText) "Hide" else "Show")
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isAccessibilityEnabled) {
                            "Accessibility Service: Active"
                        } else {
                            "Accessibility Service required to enter PIN"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isAccessibilityEnabled) {
                            ObdHealthyGreen
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            context.startActivity(android.content.Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    ) {
                        Text(if (isAccessibilityEnabled) "Accessibility Settings" else "Enable Service")
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(16.dp))

            // Highlighted App Version Footer
            val versionName = remember(context) { AppLogger.resolveVersionName(context) }
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "App Version",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.Medium
                    )
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.primary
                    ) {
                        Text(
                            text = "v$versionName",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MissingPermissionsDialog(
    onRequestPermissions: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Permissions Required",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Text(
                text = "Bluetooth Connect (BLUETOOTH_CONNECT) and Notifications (POST_NOTIFICATIONS) permissions are required on Android 15 to scan your OBD-II adapter, list paired devices, and update the foreground status notification."
            )
        },
        confirmButton = {
            Button(onClick = onRequestPermissions) {
                Text("Grant Permissions")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private fun hasObdRuntimePermissions(context: Context): Boolean {
    val hasBluetoothConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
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
    return hasBluetoothConnect && hasPostNotifications
}

private fun requiredObdPermissions(): Array<String> {
    val permissions = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        permissions.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    return permissions.toTypedArray()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogBottomSheet(onDismiss: () -> Unit) {
    val logs by AppLogger.logs.collectAsState()
    val context = LocalContext.current
    val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("System Logs", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        AppLogger.clear()
                        Toast.makeText(context, "Logs cleared!", Toast.LENGTH_SHORT).show()
                    }) {
                        Text("Clear")
                    }
                    Button(onClick = {
                        val logText = logs.joinToString("\n")
                        val clip = ClipData.newPlainText("CarConnect Logs", logText)
                        clipboardManager.setPrimaryClip(clip)
                        Toast.makeText(context, "Logs copied!", Toast.LENGTH_SHORT).show()
                    }) {
                        Text("Copy All")
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 32.dp)
            ) {
                items(logs) { log ->
                    Text(
                        text = log,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 2.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

@Composable
private fun rememberSettingsIcon(): ImageVector {
    return remember {
        ImageVector.Builder(
            name = "Settings",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).path(
            fill = SolidColor(Color.White),
            pathFillType = PathFillType.EvenOdd
        ) {
            moveTo(19.14f, 12.94f)
            curveToRelative(0.04f, -0.3f, 0.06f, -0.61f, 0.06f, -0.94f)
            curveToRelative(0f, -0.32f, -0.02f, -0.64f, -0.07f, -0.94f)
            lineToRelative(2.03f, -1.58f)
            curveToRelative(0.18f, -0.14f, 0.23f, -0.41f, 0.12f, -0.61f)
            lineToRelative(-1.92f, -3.32f)
            curveToRelative(-0.12f, -0.22f, -0.37f, -0.29f, -0.59f, -0.22f)
            lineToRelative(-2.39f, 0.96f)
            curveToRelative(-0.5f, -0.38f, -1.03f, -0.7f, -1.62f, -0.94f)
            lineToRelative(-0.36f, -2.54f)
            curveToRelative(-0.04f, -0.24f, -0.24f, -0.41f, -0.48f, -0.41f)
            horizontalLineToRelative(-3.84f)
            curveToRelative(-0.24f, 0f, -0.43f, 0.17f, -0.47f, 0.41f)
            lineToRelative(-0.36f, 2.54f)
            curveToRelative(-0.59f, 0.24f, -1.13f, 0.57f, -1.62f, 0.94f)
            lineToRelative(-2.39f, -0.96f)
            curveToRelative(-0.22f, -0.08f, -0.47f, 0f, -0.59f, 0.22f)
            lineTo(2.74f, 8.87f)
            curveToRelative(-0.12f, 0.21f, -0.08f, 0.47f, 0.12f, 0.61f)
            lineToRelative(2.03f, 1.58f)
            curveToRelative(-0.05f, 0.3f, -0.09f, 0.63f, -0.09f, 0.94f)
            curveToRelative(0f, 0.31f, 0.02f, 0.64f, 0.07f, 0.94f)
            lineToRelative(-2.03f, 1.58f)
            curveToRelative(-0.18f, 0.14f, -0.23f, 0.41f, -0.12f, 0.61f)
            lineToRelative(1.92f, 3.32f)
            curveToRelative(0.12f, 0.22f, 0.37f, 0.29f, 0.59f, 0.22f)
            lineToRelative(2.39f, -0.96f)
            curveToRelative(0.5f, 0.38f, 1.03f, 0.7f, 1.62f, 0.94f)
            lineToRelative(0.36f, 2.54f)
            curveToRelative(0.05f, 0.24f, 0.24f, 0.41f, 0.48f, 0.41f)
            horizontalLineToRelative(3.84f)
            curveToRelative(0.24f, 0f, 0.44f, -0.17f, 0.47f, -0.41f)
            lineToRelative(0.36f, -2.54f)
            curveToRelative(0.59f, -0.24f, 1.13f, -0.56f, 1.62f, -0.94f)
            lineToRelative(2.39f, 0.96f)
            curveToRelative(0.22f, 0.08f, 0.47f, 0f, 0.59f, -0.22f)
            lineToRelative(1.92f, -3.32f)
            curveToRelative(0.12f, -0.22f, 0.07f, -0.47f, -0.12f, -0.61f)
            lineTo(19.14f, 12.94f)
            close()
            moveTo(12f, 15.6f)
            curveToRelative(-1.98f, 0f, -3.6f, -1.62f, -3.6f, -3.6f)
            reflectiveCurveToRelative(1.62f, -3.6f, 3.6f, -3.6f)
            reflectiveCurveToRelative(3.6f, 1.62f, 3.6f, 3.6f)
            reflectiveCurveTo(13.98f, 15.6f, 12f, 15.6f)
            close()
        }.build()
    }
}

@Composable
fun FeatureItem(icon: String, title: String, description: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = icon,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(end = 16.dp)
        )
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
