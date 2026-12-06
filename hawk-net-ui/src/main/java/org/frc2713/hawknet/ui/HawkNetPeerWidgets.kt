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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.frc2713.hawknet.HawkNetPeer

private val PeerSyncingColor = Color(0xFFF39C12)
private val PeerInSyncColor = Color(0xFF2ECC71)
private val PeerNeedsSyncColor = Color(0xFFBA0C2F)

/**
 * One nearby [HawkNetPeer]: Peer ID, RSSI, relay-role pill, State Digest, Sync Session role and a
 * Syncing / In Sync / Needs Sync status pill.
 */
@Composable
fun HawkNetPeerRow(
    peer: HawkNetPeer,
    modifier: Modifier = Modifier,
) {
    val statusColor = when {
        peer.isSyncing -> PeerSyncingColor
        peer.isInSync -> PeerInSyncColor
        else -> PeerNeedsSyncColor
    }
    Row(
        modifier = modifier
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
                HawkNetUiFormatter.relayWillingnessBadge(peer.relayWillingness)?.let { badge ->
                    Pill(text = badge.label, color = Color(badge.colorArgb), fontSize = 10, cornerDp = 4)
                }
            }
            Text(
                text = "Digest: ${peer.digestHex}  ·  ${if (peer.weInitiate) "Initiator" else "Server"}",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Pill(text = HawkNetUiFormatter.peerStatusLabel(peer), color = statusColor, fontSize = 11, cornerDp = 6)
    }
}

/** Compact telemetry tile: small [label], bold monospace [value] and an optional [subtitle]. */
@Composable
fun HawkNetMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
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
        if (subtitle != null) {
            Text(
                text = subtitle,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Pill(text: String, color: Color, fontSize: Int, cornerDp: Int) {
    Box(
        modifier = Modifier
            .background(color, RoundedCornerShape(cornerDp.dp))
            .padding(horizontal = if (cornerDp <= 4) 6.dp else 8.dp, vertical = if (cornerDp <= 4) 2.dp else 4.dp),
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = fontSize.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
