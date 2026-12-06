package org.frc2713.hawknet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.frc2713.hawknet.HawkNetChannel
import org.frc2713.hawknet.HawkNetClient
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.HawkNetStats
import org.frc2713.hawknet.RelayBufferConfig

/**
 * Drop-in Material 3 bottom sheet inspecting live [HawkNetStats] telemetry, subscribed Channels,
 * and nearby BLE Peers for a [HawkNetClient].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HawkNetInspectorSheet(
    client: HawkNetClient,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    maxRelayBufferBytes: Long = RelayBufferConfig.DEFAULT_MAX_TOTAL_BYTES,
    onShareChannel: ((HawkNetChannel) -> Unit)? = null,
    onJoinChannelClick: (() -> Unit)? = null,
) {
    val isRunning by client.isRunning.collectAsStateWithLifecycle()
    val localDigestHex by client.localDigestHex.collectAsStateWithLifecycle()
    val stats by client.stats.collectAsStateWithLifecycle()
    val peers by client.peers.collectAsStateWithLifecycle()
    val channels by client.joinedChannels.collectAsStateWithLifecycle()

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
    ) {
        HawkNetInspectorContent(
            peerIdHex = client.peerIdHex,
            localDigestHex = localDigestHex,
            isRunning = isRunning,
            stats = stats,
            peers = peers,
            channels = channels,
            maxRelayBufferBytes = maxRelayBufferBytes,
            onShareChannel = onShareChannel,
            onJoinChannelClick = onJoinChannelClick,
        )
    }
}

/**
 * Stateless inspector body usable inside [HawkNetInspectorSheet] or embedded directly in a screen.
 */
@Composable
fun HawkNetInspectorContent(
    peerIdHex: String,
    localDigestHex: String,
    isRunning: Boolean,
    stats: HawkNetStats,
    peers: List<HawkNetPeer>,
    channels: List<HawkNetChannel>,
    modifier: Modifier = Modifier,
    maxRelayBufferBytes: Long = RelayBufferConfig.DEFAULT_MAX_TOTAL_BYTES,
    onShareChannel: ((HawkNetChannel) -> Unit)? = null,
    onJoinChannelClick: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "HawkNet Mesh Inspector",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Peer $peerIdHex  ·  Digest ${localDigestHex.ifEmpty { "--------" }}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HawkNetStatusBadge(
                isRunning = isRunning,
                stats = stats,
                peers = peers,
            )
        }

        HorizontalDivider()

        // Privacy-preserving Mesh Telemetry
        Text(
            text = "Mesh Telemetry",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HawkNetMetricTile(
                label = "Nearby Peers",
                value = "${stats.nearbyPeersTotal}",
                subtitle = "${stats.nearbySameChannelPeers} same-Channel",
                modifier = Modifier.weight(1f),
            )
            HawkNetMetricTile(
                label = "Subscribed Records",
                value = "${stats.subscribedRecordCount}",
                subtitle = "${channels.size} Channel${if (channels.size == 1) "" else "s"}",
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HawkNetMetricTile(
                label = "Relay Buffer",
                value = HawkNetUiFormatter.formatBytes(stats.relayBufferBytes),
                subtitle = "${stats.relayBufferRecordCount} foreign rec",
                modifier = Modifier.weight(1f),
            )
            HawkNetMetricTile(
                label = "Relayed for Others",
                value = "${stats.recordsRelayedForOthers}",
                subtitle = "Opaque Records",
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HawkNetMetricTile(
                label = "Radio Mode",
                value = HawkNetUiFormatter.radioModeLabel(stats.radioMode),
                subtitle = HawkNetUiFormatter.radioModeDetail(stats.radioMode),
                modifier = Modifier.weight(1f),
            )
            HawkNetMetricTile(
                label = "Relay Role",
                value = HawkNetUiFormatter.relayWillingnessLabel(stats.localRelayWillingness),
                subtitle = HawkNetUiFormatter.relayWillingnessDetail(stats.localRelayWillingness),
                modifier = Modifier.weight(1f),
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Relay Buffer Capacity",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "${HawkNetUiFormatter.formatBytes(stats.relayBufferBytes)} / ${HawkNetUiFormatter.formatBytes(maxRelayBufferBytes)}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LinearProgressIndicator(
                progress = { HawkNetUiFormatter.relayBufferFraction(stats.relayBufferBytes, maxRelayBufferBytes) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp),
            )
        }

        HorizontalDivider()

        // Subscribed Channels
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Subscribed Channels (${channels.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            if (onJoinChannelClick != null) {
                OutlinedButton(onClick = onJoinChannelClick) {
                    Text("Join Invite")
                }
            }
        }
        if (channels.isEmpty()) {
            Text(
                text = "No Channels joined yet. Create a Channel or scan a Channel Invite QR.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                channels.forEach { channel ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                RoundedCornerShape(10.dp),
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = channel.name ?: "Encrypted Channel",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                            )
                            Text(
                                text = "ID: ${channel.channelIdHex}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (onShareChannel != null) {
                            TextButton(onClick = { onShareChannel(channel) }) {
                                Text("Share QR")
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider()

        // Nearby Peers
        Text(
            text = "Nearby Peers (${peers.size})",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        if (peers.isEmpty()) {
            Text(
                text = if (isRunning) {
                    "Scanning for nearby HawkNet Peers over BLE..."
                } else {
                    "Mesh is stopped."
                },
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                peers.forEach { peer -> HawkNetPeerRow(peer = peer) }
            }
        }
    }
}
