package org.frc2713.hawknet.relay.ui.sheets

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import org.frc2713.hawknet.relay.ui.components.StatusChiclet
import org.frc2713.hawknet.relay.ui.theme.BrandFonts
import org.frc2713.hawknet.relay.ui.theme.LocalBrandTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbyPeersSheet(
    peers: List<HawkNetPeer>,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        LazyColumn(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            item { SheetHeading("NEARBY PEERS (${peers.size})", onDismiss) }
            item {
                Text("Peers use random IDs. Team numbers and Channel names stay private.",
                    style = MaterialTheme.typography.bodyMedium)
            }
            if (peers.isEmpty()) {
                item {
                    Text("No nearby Peers. Scouting tablets and other relay phones appear here when they come within Bluetooth range.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(peers.sortedByDescending { it.rssi }, key = { it.peerIdHex }) { PeerRow(peer = it) }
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
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
