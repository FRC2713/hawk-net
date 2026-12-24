package org.frc2713.hawknet.relay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import org.frc2713.hawknet.HawkNetClient
import org.frc2713.hawknet.relay.relay.RelayController
import org.frc2713.hawknet.relay.ui.OnboardingScreen
import org.frc2713.hawknet.relay.ui.RelayDashboardScreen
import org.frc2713.hawknet.relay.ui.components.StationAmbientScreen
import org.frc2713.hawknet.relay.ui.theme.HawkNetRelayTheme
import org.frc2713.hawknet.relay.ui.theme.LocalBrandTokens

class MainActivity : ComponentActivity() {
    private val controller: RelayController
        get() = (application as HawkNetRelayApp).relayController

    private var startRelayAfterPermissions: Boolean = false

    private var accessDenied by mutableStateOf(false)

    private val appSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { finishAccessRequest(showDenial = false) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { finishAccessRequest(showDenial = true) }

    private fun finishAccessRequest(showDenial: Boolean) {
        controller.refreshPermissionsAndBluetooth()
        val granted = HawkNetClient.hasRequiredPermissions(this)
        accessDenied = !granted && showDenial
        if (granted) {
            controller.completeOnboarding()
            if (startRelayAfterPermissions) controller.setUserWantsRelay(true)
        }
        startRelayAfterPermissions = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startRelayAfterPermissions = savedInstanceState?.getBoolean("startAfterPermissions") ?: false
        accessDenied = savedInstanceState?.getBoolean("accessDenied") ?: false
        enableEdgeToEdge()

        setContent {
            HawkNetRelayTheme {
                val state by controller.uiState.collectAsState()
                var showAmbientStationView by rememberSaveable { mutableStateOf(false) }
                var showIntroReplay by rememberSaveable { mutableStateOf(false) }

                val keepScreenOn = state.preferences.stationModeEnabled && state.isActivelyRelaying
                LaunchedEffect(keepScreenOn) {
                    if (keepScreenOn) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                // Close the station display when its relay stops.
                LaunchedEffect(state.preferences.stationModeEnabled, state.isActivelyRelaying) {
                    if (!state.preferences.stationModeEnabled || !state.isActivelyRelaying) {
                        showAmbientStationView = false
                    }
                }

                BackHandler(enabled = showIntroReplay || showAmbientStationView) {
                    showIntroReplay = false
                    showAmbientStationView = false
                }
                if (accessDenied && !state.hasBluetoothPermissions) {
                    val canRetry = HawkNetClient.REQUIRED_PERMISSIONS.any { permission ->
                        checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED &&
                            shouldShowRequestPermissionRationale(permission)
                    }
                    AlertDialog(
                        onDismissRequest = { accessDenied = false },
                        title = { Text("Nearby devices access needed") },
                        text = {
                            Text(if (canRetry) "Allow Nearby devices so your phone can find other Peers over Bluetooth."
                                else "In Android app settings, open Permissions and allow Nearby devices to start relaying.")
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                accessDenied = false
                                if (canRetry) {
                                    requestRuntimePermissions(startAfterGrant = true)
                                } else {
                                    startRelayAfterPermissions = true
                                    appSettingsLauncher.launch(Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", packageName, null),
                                    ))
                                }
                            }) { Text(if (canRetry) "Try again" else "App settings", color = LocalBrandTokens.current.link) }
                        },
                        dismissButton = {
                            TextButton(onClick = { accessDenied = false }) {
                                Text("Cancel", color = LocalBrandTokens.current.link)
                            }
                        },
                    )
                }
                when {
                    showIntroReplay -> {
                        OnboardingScreen(
                            onGrantPermissionsAndStart = {
                                showIntroReplay = false
                                requestRuntimePermissions(startAfterGrant = true)
                            },
                            isReplay = true,
                            onDismissReplay = { showIntroReplay = false },
                        )
                    }

                    !state.hasBluetoothPermissions && !state.preferences.onboardingCompleted -> {
                        OnboardingScreen(
                            onGrantPermissionsAndStart = {
                                requestRuntimePermissions(startAfterGrant = true)
                            },
                        )
                    }

                    showAmbientStationView && state.preferences.stationModeEnabled && state.isActivelyRelaying -> {
                        StationAmbientScreen(
                            state = state,
                            onExitStationView = { showAmbientStationView = false },
                        )
                    }

                    else -> {
                        RelayDashboardScreen(
                            state = state,
                            onRequestAccess = { requestRuntimePermissions(startAfterGrant = true) },
                            onToggleRelay = {
                                if (!state.hasBluetoothPermissions && !state.userWantsRelay) {
                                    requestRuntimePermissions(startAfterGrant = true)
                                } else {
                                    startRelayAfterPermissions = false
                                    controller.toggleRelay()
                                }
                            },
                            onOpenBluetoothSettings = {
                                runCatching {
                                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                                }
                            },
                            onOpenBatterySettings = {
                                openBatterySettings()
                            },
                            onStationModeChanged = { enabled ->
                                controller.setStationModeEnabled(enabled)
                            },
                            onEnterAmbientStationView = {
                                showAmbientStationView = true
                            },
                            onBatteryThresholdChanged = controller::setBatteryThreshold,
                            onClearRelayBuffer = controller::clearRelayBuffer,
                            onResetLifetimeStats = controller::resetLifetimeStats,
                            onReplayIntro = { showIntroReplay = true },
                        )
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("startAfterPermissions", startRelayAfterPermissions)
        outState.putBoolean("accessDenied", accessDenied)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        controller.refreshPermissionsAndBluetooth()
    }

    private fun requestRuntimePermissions(startAfterGrant: Boolean) {
        startRelayAfterPermissions = startAfterGrant
        val permissions = buildList {
            addAll(HawkNetClient.REQUIRED_PERMISSIONS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        permissionLauncher.launch(permissions)
    }

    private fun openBatterySettings() {
        val batteryIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val appDetailsIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        if (runCatching { startActivity(batteryIntent) }.isFailure) {
            runCatching { startActivity(appDetailsIntent) }
        }
    }
}
