package org.frc2713.hawknet.relay.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SwapHoriz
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.relay.relay.RelayFormatters
import org.frc2713.hawknet.relay.relay.RelayRunStatus
import org.frc2713.hawknet.relay.relay.RelayUiState
import org.frc2713.hawknet.relay.ui.components.BrandCalloutRail
import org.frc2713.hawknet.relay.ui.components.BrandNumeralMark
import org.frc2713.hawknet.relay.ui.components.MeshPulseRing
import org.frc2713.hawknet.relay.ui.components.MetricCard
import org.frc2713.hawknet.relay.ui.sheets.NearbyPeersSheet
import org.frc2713.hawknet.relay.ui.sheets.PrivacySheet
import org.frc2713.hawknet.relay.ui.sheets.SettingsSheet
import org.frc2713.hawknet.relay.ui.theme.BrandColors
import org.frc2713.hawknet.relay.ui.theme.BrandFonts
import org.frc2713.hawknet.relay.ui.theme.LocalBrandTokens

@Composable
fun RelayDashboardScreen(
    state: RelayUiState,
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
    var showPeersSheet by remember { mutableStateOf(false) }
    var showSettingsSheet by remember { mutableStateOf(false) }
    var showPrivacySheet by remember { mutableStateOf(false) }

    val tokens = LocalBrandTokens.current

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Top bar with motorsport True Red rule
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "HAWKNET RELAY",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = "Relay Peer · ${state.peerIdHex}",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = BrandFonts.RobotoMono,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (state.preferences.stationModeEnabled && state.isActivelyRelaying) {
                            IconButton(onClick = onEnterAmbientStationView) {
                                Icon(
                                    imageVector = Icons.Rounded.DarkMode,
                                    contentDescription = "Ambient Station View",
                                    tint = BrandColors.LightTeal,
                                )
                            }
                        }
                        IconButton(onClick = { showPrivacySheet = true }) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = "Privacy and How It Works",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = { showSettingsSheet = true }) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = "Settings",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .background(BrandColors.TrueRed),
                )
            }

            // Contextual status callout when paused (BRAND.md §7 Callout Rail)
            if (state.runStatus == RelayRunStatus.PAUSED_BLUETOOTH_OFF) {
                StatusBanner(
                    icon = Icons.Rounded.BluetoothDisabled,
                    message = "Bluetooth is off. Relaying will resume automatically when Bluetooth turns back on.",
                    actionLabel = "Bluetooth",
                    onAction = onOpenBluetoothSettings,
                )
            } else if (state.runStatus == RelayRunStatus.PAUSED_LOW_BATTERY) {
                StatusBanner(
                    icon = Icons.Rounded.BatteryAlert,
                    message = "Paused to protect battery (below ${state.preferences.batteryThresholdPercent}%). Resumes automatically when plugged in.",
                    actionLabel = "Settings",
                    onAction = { showSettingsSheet = true },
                )
            }

            // Hero animated pulse ring + Start/Stop button
            MeshPulseRing(
                status = state.runStatus,
                isSyncing = state.isSyncingAnyPeer,
                nearbyPeerCount = state.nearbyPeers.size,
                onToggle = onToggleRelay,
            )

            // 2x2 Live Metric Grid
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MetricCard(
                        title = "Nearby Peers",
                        value = state.nearbyPeers.size.toString(),
                        subtitle = if (state.nearbyPeers.isEmpty()) {
                            "Tap to inspect"
                        } else {
                            val syncing = state.nearbyPeers.count { it.isSyncing }
                            if (syncing > 0) "$syncing syncing now" else "Tap to inspect"
                        },
                        icon = Icons.Rounded.Devices,
                        accentColor = BrandColors.TrueRed,
                        isNumericValue = true,
                        onClick = { showPeersSheet = true },
                        modifier = Modifier.weight(1f),
                    )

                    MetricCard(
                        title = "Records Relayed",
                        value = state.sessionRecordsRelayed.toString(),
                        subtitle = "${state.preferences.lifetimeRecordsRelayed} all-time",
                        icon = Icons.Rounded.SwapHoriz,
                        accentColor = BrandColors.LightTeal,
                        isNumericValue = true,
                        modifier = Modifier.weight(1f),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MetricCard(
                        title = "Relay Buffer",
                        value = RelayFormatters.formatBytes(state.relayBufferBytes),
                        subtitle = "${state.relayBufferRecordCount} encrypted · 32 MB max",
                        icon = Icons.Rounded.Memory,
                        accentColor = BrandColors.TrueRed,
                        isNumericValue = true,
                        progress = state.relayBufferFraction,
                        modifier = Modifier.weight(1f),
                    )

                    val roleLabel = when {
                        state.runStatus == RelayRunStatus.PAUSED_LOW_BATTERY ||
                            state.runStatus == RelayRunStatus.PAUSED_BLUETOOTH_OFF -> "Paused"
                        !state.isActivelyRelaying -> "Standby"
                        state.localRelayWillingness == RelayWillingness.BACKBONE -> "Backbone"
                        state.localRelayWillingness == RelayWillingness.PREFERRED -> "Preferred"
                        else -> "Active"
                    }
                    val roleSubtitle = buildString {
                        if (state.preferences.stationModeEnabled) {
                            append("Station")
                        } else if (state.isCharging) {
                            append("Charging")
                        } else {
                            append("Pocket")
                        }
                        state.batteryPercent?.let { append(" · $it%") }
                    }
                    val roleAccent = when {
                        state.runStatus == RelayRunStatus.PAUSED_LOW_BATTERY ||
                            state.runStatus == RelayRunStatus.PAUSED_BLUETOOTH_OFF -> BrandColors.CoolGrey7
                        state.localRelayWillingness == RelayWillingness.BACKBONE && state.isActivelyRelaying ->
                            BrandColors.LightTeal
                        state.isActivelyRelaying -> BrandColors.TrueRed
                        else -> BrandColors.CoolGrey7
                    }

                    MetricCard(
                        title = "Relay Role",
                        value = roleLabel,
                        subtitle = roleSubtitle,
                        icon = Icons.Rounded.Bolt,
                        accentColor = roleAccent,
                        isNumericValue = false,
                        onClick = { showSettingsSheet = true },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Compact all-time local impact strip
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ImpactStat(
                        label = "ACTIVE TIME",
                        value = RelayFormatters.formatDuration(state.preferences.lifetimeActiveSeconds),
                    )
                    ImpactStat(
                        label = "PEAK PEERS",
                        value = state.preferences.peakNearbyPeers.toString(),
                    )
                    ImpactStat(
                        label = "BUFFER TTL",
                        value = "24h",
                    )
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            // Footer with unmodified 2713 mark (minimum 24dp height + 12dp clear space)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(bottom = 8.dp),
            ) {
                BrandNumeralMark(
                    height = 24.dp,
                    onDarkSurface = tokens.isDark,
                )
                Text(
                    text = "Zero internet permission · Zero decryption · Red Hawk Robotics",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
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
private fun StatusBanner(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    message: String,
    actionLabel: String,
    onAction: () -> Unit,
) {
    val tokens = LocalBrandTokens.current
    BrandCalloutRail(railColor = tokens.calloutRuleRail) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tokens.calloutRuleRail,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onAction,
                colors = ButtonDefaults.textButtonColors(contentColor = tokens.link),
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.titleSmall,
                )
            }
        }
    }
}

@Composable
private fun ImpactStat(
    label: String,
    value: String,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(
                fontFamily = BrandFonts.RobotoMono,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
