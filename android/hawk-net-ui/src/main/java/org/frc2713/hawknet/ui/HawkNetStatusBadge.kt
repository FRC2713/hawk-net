package org.frc2713.hawknet.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.frc2713.hawknet.HawkNetClient
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.HawkNetState
import org.frc2713.hawknet.HawkNetStats

private val StatusColorStopped = Color(0xFFE74C3C)
private val StatusColorError = Color(0xFFE67E22)
private val StatusColorScanning = Color(0xFF64B5F6)
private val StatusColorActive = Color(0xFF2ECC71)
private val StatusColorSyncing = Color(0xFFF39C12)

/**
 * Drop-in compact status badge backed directly by [HawkNetClient].
 *
 * Tap [onClick] to open [HawkNetInspectorSheet].
 */
@Composable
fun HawkNetStatusBadge(
    client: HawkNetClient,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val isRunning by client.isRunning.collectAsStateWithLifecycle()
    val state by client.state.collectAsStateWithLifecycle()
    val stats by client.stats.collectAsStateWithLifecycle()
    val peers by client.peers.collectAsStateWithLifecycle()
    HawkNetStatusBadge(
        isRunning = isRunning,
        stats = stats,
        peers = peers,
        state = state,
        modifier = modifier,
        onClick = onClick,
    )
}

/**
 * Stateless overload of [HawkNetStatusBadge] for custom state hoisting and Compose previews.
 */
@Composable
fun HawkNetStatusBadge(
    isRunning: Boolean,
    stats: HawkNetStats,
    peers: List<HawkNetPeer> = emptyList(),
    modifier: Modifier = Modifier,
    state: HawkNetState? = null,
    onClick: (() -> Unit)? = null,
) {
    val uiState = HawkNetUiFormatter.deriveBadgeState(
        isRunning = isRunning,
        stats = stats,
        peers = peers,
        state = state,
    )
    val dotColor = when (uiState.status) {
        HawkNetBadgeStatus.STOPPED -> StatusColorStopped
        HawkNetBadgeStatus.ERROR -> StatusColorError
        HawkNetBadgeStatus.SCANNING -> StatusColorScanning
        HawkNetBadgeStatus.ACTIVE -> StatusColorActive
        HawkNetBadgeStatus.SYNCING -> StatusColorSyncing
    }

    Surface(
        modifier = modifier.then(
            if (onClick != null) {
                Modifier.clickable(role = Role.Button, onClick = onClick)
            } else {
                Modifier
            },
        ),
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, dotColor.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .background(color = dotColor, shape = CircleShape),
            )
            Text(
                text = uiState.label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (isRunning && uiState.sameChannelPeerCount > 0) {
                Text(
                    text = "${uiState.sameChannelPeerCount} shared",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = StatusColorActive,
                )
            }
        }
    }
}
