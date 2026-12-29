package org.frc2713.hawknet.relay.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.frc2713.hawknet.HawkNetFormat
import org.frc2713.hawknet.relay.relay.RelayRunStatus
import org.frc2713.hawknet.relay.relay.RelayUiState
import org.frc2713.hawknet.relay.ui.components.BrandNumeralMark
import org.frc2713.hawknet.relay.ui.sheets.NearbyPeersSheet
import org.frc2713.hawknet.relay.ui.sheets.PrivacySheet
import org.frc2713.hawknet.relay.ui.sheets.SettingsSheet
import org.frc2713.hawknet.relay.ui.theme.BrandColors
import org.frc2713.hawknet.relay.ui.theme.BrandFonts
import org.frc2713.hawknet.relay.ui.theme.LocalBrandTokens

@Composable
fun RelayDashboardScreen(
    state: RelayUiState,
    onRequestAccess: () -> Unit,
    onToggleRelay: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onStationModeChanged: (Boolean) -> Unit,
    onEnterAmbientStationView: () -> Unit,
    onBatteryThresholdChanged: (Int) -> Unit,
    onClearRelayBuffer: () -> Unit,
    onResetLifetimeStats: () -> Unit,
    onReplayIntro: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showPeersSheet by rememberSaveable { mutableStateOf(false) }
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }
    var showPrivacySheet by rememberSaveable { mutableStateOf(false) }

    val tokens = LocalBrandTokens.current

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .wrapContentWidth(Alignment.CenterHorizontally)
                .widthIn(max = 640.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("HAWKNET RELAY", modifier = Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                IconButton(onClick = { showPrivacySheet = true }) {
                    Icon(Icons.Rounded.Shield, contentDescription = "Privacy and how it works")
                }
                IconButton(onClick = { showSettingsSheet = true }) {
                    Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                }
            }
            Surface(color = if (state.isActivelyRelaying) BrandColors.TrueRed else BrandColors.Charcoal, shape = RoundedCornerShape(8.dp)) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(if (state.preferences.stationModeEnabled) "Dedicated Station Mode" else "Pocket Mode",
                        style = MaterialTheme.typography.titleSmall, color = BrandColors.White)
                    val status = when (state.runStatus) {
                        RelayRunStatus.ACTIVE -> if (state.isSyncingAnyPeer) "SYNCING" else "RELAYING"
                        RelayRunStatus.STOPPED -> "RELAY STOPPED"
                        RelayRunStatus.NEEDS_PERMISSIONS -> "ACCESS NEEDED"
                        else -> "RELAY PAUSED"
                    }
                    Text(status, style = MaterialTheme.typography.displaySmall, color = BrandColors.White)
                    val description = when (state.runStatus) {
                        RelayRunStatus.ACTIVE -> if (state.isSyncingAnyPeer) "Exchanging encrypted Records with a nearby Peer."
                            else "Listening for nearby Peers over Bluetooth."
                        RelayRunStatus.STOPPED -> "Start relaying to pass encrypted scouting Records over Bluetooth."
                        RelayRunStatus.NEEDS_PERMISSIONS -> "Allow Nearby devices so HawkNet Relay can use Bluetooth."
                        RelayRunStatus.PAUSED_BLUETOOTH_OFF -> "Turn Bluetooth on to resume relaying."
                        RelayRunStatus.PAUSED_LOW_BATTERY -> "Battery below ${state.preferences.batteryThresholdPercent}%. Plug in to resume."
                    }
                    Text(description, style = MaterialTheme.typography.bodyMedium, color = BrandColors.White)
                    val (actionLabel, action) = when (state.runStatus) {
                        RelayRunStatus.NEEDS_PERMISSIONS -> "Allow Nearby devices" to onRequestAccess
                        RelayRunStatus.PAUSED_BLUETOOTH_OFF -> "Bluetooth settings" to onOpenBluetoothSettings
                        RelayRunStatus.PAUSED_LOW_BATTERY -> "Battery threshold" to { showSettingsSheet = true }
                        RelayRunStatus.ACTIVE -> "Stop relay" to onToggleRelay
                        RelayRunStatus.STOPPED -> "Start relay" to onToggleRelay
                    }
                    Button(
                        onClick = action,
                        colors = ButtonDefaults.buttonColors(containerColor = BrandColors.White, contentColor = BrandColors.TrueRed),
                    ) { Text(actionLabel) }
                    if (state.userWantsRelay && !state.isActivelyRelaying) {
                        TextButton(onClick = onToggleRelay) { Text("Stop relay", color = BrandColors.White) }
                    }
                }
            }
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Mesh activity", style = MaterialTheme.typography.titleMedium)
                Surface(onClick = { showPeersSheet = true }, color = MaterialTheme.colorScheme.surface,
                    contentColor = tokens.link, shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
                    ActivityRow("Nearby Peers", state.nearbyPeers.size.toString(), opensDetails = true)
                }
                ActivityRow("Records relayed this session", state.sessionRecordsRelayed.toString())
                ActivityRow("Relay Buffer", HawkNetFormat.bytes(state.relayBufferBytes))
            }
            if (state.preferences.stationModeEnabled && state.isActivelyRelaying) {
                OutlinedButton(onClick = onEnterAmbientStationView) { Text("Show station display", color = tokens.link) }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                BrandNumeralMark()
                Text("Red Hawk Robotics", style = MaterialTheme.typography.labelSmall)
            }
        }
    }

    if (showPeersSheet) {
        NearbyPeersSheet(
            peers = state.nearbyPeers,
            onDismiss = { showPeersSheet = false },
        )
    }

    if (showSettingsSheet) {
        SettingsSheet(
            state = state,
            onStationModeChanged = onStationModeChanged,
            onBatteryThresholdChanged = onBatteryThresholdChanged,
            onOpenBatterySettings = onOpenBatterySettings,
            onClearRelayBuffer = onClearRelayBuffer,
            onResetLifetimeStats = onResetLifetimeStats,
            onDismiss = { showSettingsSheet = false },
        )
    }

    if (showPrivacySheet) {
        PrivacySheet(
            peerIdHex = state.peerIdHex,
            onReplayIntro = onReplayIntro,
            onDismiss = { showPrivacySheet = false },
        )
    }
}

@Composable
private fun ActivityRow(label: String, value: String, opensDetails: Boolean = false) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 8.dp)) {
        val stack = maxWidth / LocalDensity.current.fontScale < 230.dp
        val figure: @Composable () -> Unit = {
            Text(value, style = MaterialTheme.typography.titleMedium.copy(fontFamily = BrandFonts.RobotoMono))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyMedium)
                if (stack) figure()
            }
            if (!stack) figure()
            if (opensDetails) Icon(Icons.Rounded.ChevronRight, contentDescription = null)
        }
    }
}
