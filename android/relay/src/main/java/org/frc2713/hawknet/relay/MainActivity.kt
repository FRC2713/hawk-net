package org.frc2713.hawknet.relay

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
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

class MainActivity : ComponentActivity() {
    private val controller: RelayController
        get() = (application as HawkNetRelayApp).relayController

    private var startRelayAfterPermissions: Boolean = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        controller.refreshPermissionsAndBluetooth()
        if (HawkNetClient.hasRequiredPermissions(this)) {
            controller.completeOnboarding()
            if (startRelayAfterPermissions) {
                startRelayAfterPermissions = false
                controller.setUserWantsRelay(true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

                // Automatically enter ambient OLED view when Station Mode is toggled on while active
                LaunchedEffect(state.preferences.stationModeEnabled, state.isActivelyRelaying) {
                    if (!state.preferences.stationModeEnabled || !state.isActivelyRelaying) {
                        showAmbientStationView = false
                    }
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
                            onToggleRelay = {
                                if (!state.hasBluetoothPermissions && !state.userWantsRelay) {
                                    requestRuntimePermissions(startAfterGrant = true)
                                } else {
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
                                if (enabled && state.isActivelyRelaying) {
                                    showAmbientStationView = true
                                }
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
