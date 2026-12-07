package org.frc2713.hawknet.relay.ui.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.SignalCellularAlt1Bar
import androidx.compose.material.icons.rounded.SignalCellularAlt2Bar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.relay.relay.RelayFormatters
import org.frc2713.hawknet.relay.ui.components.BrandCalloutRail
import org.frc2713.hawknet.relay.ui.components.StatusChiclet
import org.frc2713.hawknet.relay.ui.theme.BrandFonts
import org.frc2713.hawknet.relay.ui.theme.LocalBrandTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbyPeersSheet(
    peers: List<HawkNetPeer>,
    onDismiss: () -> Unit,
) {
    val tokens = LocalBrandTokens.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "NEARBY PEERS (${peers.size})",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
            )

            BrandCalloutRail(railColor = tokens.calloutContextRail) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = tokens.calloutContextRail,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "Only anonymized Peer IDs and signal strength are visible. No team numbers or Channel names are broadcast.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (peers.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "No HawkNet Peers detected nearby yet. When scouting tablets or other Relay Peers come within Bluetooth range, they will appear here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(peers.sortedByDescending { it.rssi }, key = { it.peerIdHex }) { peer ->
                        PeerRow(peer = peer)
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun PeerRow(peer: HawkNetPeer) {
    val tokens = LocalBrandTokens.current
    val bars = RelayFormatters.rssiSignalBars(peer.rssi)
    val signalIcon = when {
        bars >= 3 -> Icons.Rounded.SignalCellularAlt
        bars == 2 -> Icons.Rounded.SignalCellularAlt2Bar
        else -> Icons.Rounded.SignalCellularAlt1Bar
    }
    val statusLabel = when {
        peer.isSyncing -> "Syncing"
        peer.isInSync -> "In Sync"
        else -> "Pending"
    }
    val (chicletBg, chicletFg) = when {
        peer.isSyncing -> tokens.chicletSyncingBg to tokens.chicletSyncingFg
        peer.isInSync -> tokens.chicletInSyncBg to tokens.chicletInSyncFg
        else -> tokens.chicletPendingBg to tokens.chicletPendingFg
    }
    val willingnessLabel = when (peer.relayWillingness) {
        RelayWillingness.BACKBONE -> "Backbone"
        RelayWillingness.PREFERRED -> "Preferred"
        RelayWillingness.NORMAL -> "Normal"
        RelayWillingness.MINIMAL -> "Minimal"
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Peer ${peer.peerIdHex}",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontFamily = BrandFonts.RobotoMono,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "$willingnessLabel · ${peer.rssi} dBm",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                StatusChiclet(
                    text = statusLabel,
                    backgroundColor = chicletBg,
                    contentColor = chicletFg,
                )
                Icon(
                    imageVector = signalIcon,
                    contentDescription = "${peer.rssi} dBm",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
