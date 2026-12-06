package org.frc2713.hawknet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.frc2713.hawknet.HawkNetChannel
import org.frc2713.hawknet.HawkNetClient
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.HawkNetStats
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.RelayWillingness

private val PeerSyncingColor = Color(0xFFF39C12)
private val PeerInSyncColor = Color(0xFF2ECC71)
private val PeerNeedsSyncColor = Color(0xFFBA0C2F)
private val WillingnessBackboneColor = Color(0xFF6C5CE7)
private val WillingnessPreferredColor = Color(0xFF0984E3)
private val WillingnessMinimalColor = Color(0xFF636E72)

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
    val isRunning by client.isRunning.collectAsState()
    val localDigestHex by client.localDigestHex.collectAsState()
    val stats by client.stats.collectAsState()
    val peers by client.peers.collectAsState()
    val channels by client.joinedChannels.collectAsState()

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
            InspectorMetricTile(
                label = "Nearby Peers",
                value = "${stats.nearbyPeersTotal}",
                subtitle = "${stats.nearbySameChannelPeers} same-Channel",
                modifier = Modifier.weight(1f),
            )
            InspectorMetricTile(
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
            InspectorMetricTile(
                label = "Relay Buffer",
                value = HawkNetUiFormatter.formatBytes(stats.relayBufferBytes),
                subtitle = "${stats.relayBufferRecordCount} foreign rec",
                modifier = Modifier.weight(1f),
            )
            InspectorMetricTile(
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
            InspectorMetricTile(
                label = "Radio Mode",
                value = HawkNetUiFormatter.radioModeLabel(stats.radioMode),
                subtitle = HawkNetUiFormatter.radioModeDetail(stats.radioMode),
                modifier = Modifier.weight(1f),
            )
            InspectorMetricTile(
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
                peers.forEach { peer ->
                    val statusColor = when {
                        peer.isSyncing -> PeerSyncingColor
                        peer.isInSync -> PeerInSyncColor
                        else -> PeerNeedsSyncColor
                    }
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "${peer.peerIdHex}  (${peer.rssi} dBm)",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                )
                                val badgeLabel = HawkNetUiFormatter.relayWillingnessBadgeLabel(peer.relayWillingness)
                                if (badgeLabel != null) {
                                    val badgeColor = when (peer.relayWillingness) {
                                        RelayWillingness.BACKBONE -> WillingnessBackboneColor
                                        RelayWillingness.PREFERRED -> WillingnessPreferredColor
                                        RelayWillingness.MINIMAL -> WillingnessMinimalColor
                                        RelayWillingness.NORMAL -> WillingnessMinimalColor
                                    }
                                    Box(
                                        modifier = Modifier
                                            .background(badgeColor, RoundedCornerShape(4.dp))
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = badgeLabel,
                                            color = Color.White,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }
                            Text(
                                text = "Digest: ${peer.digestHex}  ·  ${if (peer.weInitiate) "Initiator" else "Server"}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .background(statusColor, RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = HawkNetUiFormatter.peerStatusLabel(peer),
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InspectorMetricTile(
    label: String,
    value: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
        )
        Text(
            text = subtitle,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
