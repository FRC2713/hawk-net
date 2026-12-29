package org.frc2713.hawknet.relay.ui.sheets

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.unit.dp
import org.frc2713.hawknet.HawkNetFormat
import org.frc2713.hawknet.relay.data.RelayPreferences
import org.frc2713.hawknet.relay.relay.RelayFormatters
import org.frc2713.hawknet.relay.relay.RelayUiState
import org.frc2713.hawknet.relay.ui.theme.BrandColors
import org.frc2713.hawknet.relay.ui.theme.BrandFonts
import org.frc2713.hawknet.relay.ui.theme.LocalBrandTokens
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    state: RelayUiState,
    onStationModeChanged: (Boolean) -> Unit,
    onBatteryThresholdChanged: (Int) -> Unit,
    onOpenBatterySettings: () -> Unit,
    onClearRelayBuffer: () -> Unit,
    onResetLifetimeStats: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmClearBuffer by remember { mutableStateOf(false) }
    var confirmResetStats by remember { mutableStateOf(false) }

    val tokens = LocalBrandTokens.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SheetHeading("SETTINGS", onDismiss)

            // Dedicated Station Mode
            Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = state.preferences.stationModeEnabled,
                    role = Role.Switch,
                    onValueChange = onStationModeChanged,
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Dedicated Station Mode",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Keep a plugged-in phone or tablet acting as a Backbone Relay Peer, with an optional dim status display from the dashboard.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.preferences.stationModeEnabled,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(
                        uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                        uncheckedThumbColor = MaterialTheme.colorScheme.onSurface,
                        uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                        checkedBorderColor = MaterialTheme.colorScheme.onSurface,
                        checkedThumbColor = BrandColors.White,
                        checkedTrackColor = BrandColors.TrueRed,
                    ),
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Battery protection slider
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Pause below",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "${state.preferences.batteryThresholdPercent}%",
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = BrandFonts.RobotoMono,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = tokens.emphasisText,
                    )
                }
                Text(
                    text = "Pauses relaying automatically while unplugged to protect your battery. Plug in to resume.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    modifier = Modifier.semantics { contentDescription = "Battery pause threshold in percent" },
                    value = state.preferences.batteryThresholdPercent.toFloat(),
                    onValueChange = { onBatteryThresholdChanged((it / 5f).roundToInt() * 5) },
                    valueRange = RelayPreferences.MIN_BATTERY_THRESHOLD_PERCENT.toFloat()..
                        RelayPreferences.MAX_BATTERY_THRESHOLD_PERCENT.toFloat(),
                    steps = 8,
                    colors = SliderDefaults.colors(
                        thumbColor = tokens.link,
                        activeTickColor = androidx.compose.ui.graphics.Color.Transparent,
                        inactiveTickColor = androidx.compose.ui.graphics.Color.Transparent,
                        activeTrackColor = tokens.link,
                        inactiveTrackColor = MaterialTheme.colorScheme.outline,
                    ),
                )
            }

            OutlinedButton(
                onClick = onOpenBatterySettings,
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = tokens.link),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Open Android Battery Settings",
                    style = MaterialTheme.typography.titleSmall,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Text("Relay role · ${state.localRelayWillingness.label}",
                style = MaterialTheme.typography.titleMedium)

            // Relay Buffer info & clear
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Relay Buffer",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${state.relayBufferRecordCount} encrypted Records · ${HawkNetFormat.bytes(state.relayBufferBytes)} of 32 MB. Records expire within 24 hours.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { confirmClearBuffer = true },
                    enabled = state.relayBufferRecordCount > 0,
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = tokens.link),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Clear Relay Buffer",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Lifetime stats reset
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Lifetime activity",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "All-time: ${state.preferences.lifetimeRecordsRelayed} Records · ${RelayFormatters.formatDuration(state.preferences.lifetimeActiveSeconds)} active · Peak ${state.preferences.peakNearbyPeers} Peers. Kept only on this device.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { confirmResetStats = true },
                    shape = RoundedCornerShape(6.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = tokens.link),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Reset Local Counters",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
        }
    }

    if (confirmClearBuffer) {
        AlertDialog(
            onDismissRequest = { confirmClearBuffer = false },
            title = {
                Text(
                    text = "Clear Relay Buffer?",
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Text(
                    text = "Remove all ${state.relayBufferRecordCount} cached encrypted Records from this device? Nearby Peers will re-sync any active Records automatically.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClearBuffer = false
                        onClearRelayBuffer()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = tokens.link),
                ) {
                    Text("Clear", style = MaterialTheme.typography.titleSmall)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmClearBuffer = false },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                ) {
                    Text("Cancel", style = MaterialTheme.typography.titleSmall)
                }
            },
        )
    }

    if (confirmResetStats) {
        AlertDialog(
            onDismissRequest = { confirmResetStats = false },
            title = {
                Text(
                    text = "Reset local counters?",
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Text(
                    text = "Reset your on-device counters for Records relayed, active time, and peak Peers back to zero?",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmResetStats = false
                        onResetLifetimeStats()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = tokens.link),
                ) {
                    Text("Reset", style = MaterialTheme.typography.titleSmall)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmResetStats = false },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                ) {
                    Text("Cancel", style = MaterialTheme.typography.titleSmall)
                }
            },
        )
    }
}
