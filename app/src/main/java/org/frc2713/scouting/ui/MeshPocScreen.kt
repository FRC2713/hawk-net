package org.frc2713.scouting.ui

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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.frc2713.hawknet.HawkNetPeer
import org.frc2713.hawknet.HawkNetRecord
import org.frc2713.hawknet.HawkNetStats
import org.frc2713.hawknet.ui.HawkNetStatusBadge
import org.frc2713.hawknet.ui.HawkNetUiFormatter
import org.frc2713.scouting.data.SampleRecordFactory

@Composable
fun MeshPocScreen(
    peerIdHex: String,
    displayLabel: String,
    localDigestHex: String,
    activeChannelLabel: String,
    isRunning: Boolean,
    hasBlePermissions: Boolean,
    peers: List<HawkNetPeer>,
    stats: HawkNetStats,
    records: List<HawkNetRecord>,
    logs: List<String>,
    onLabelChanged: (String) -> Unit,
    onRequestPermissions: () -> Unit,
    onCreateSampleRecord: () -> Unit,
    onClearLocalRecords: () -> Unit,
    onOpenInspector: () -> Unit = {},
    onShareChannelQr: (() -> Unit)? = null,
    onOpenJoinInvite: () -> Unit = {},
) {
    Surface(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        text = "2713 BLE Mesh Sync POC",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Peer ID: $peerIdHex  |  Digest: ${localDigestHex.ifEmpty { "--------" }}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        color = Color(0xFFB5B5C0),
                    )
                    Text(
                        text = "Channel: $activeChannelLabel (AES-256-GCM)",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = Color(0xFF9CD6A5),
                    )
                }

                HawkNetStatusBadge(
                    isRunning = isRunning,
                    stats = stats,
                    peers = peers,
                    onClick = onOpenInspector,
                )
            }

            if (!hasBlePermissions) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF3A161D)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Bluetooth permissions are required to discover and sync peers.")
                        Button(onClick = onRequestPermissions) {
                            Text("Grant Permissions")
                        }
                    }
                }
            }

            // Controls Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = displayLabel,
                    onValueChange = onLabelChanged,
                    label = { Text("Tablet label") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onCreateSampleRecord,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                ) {
                    Text("Create Sample Record")
                }
                OutlinedButton(onClick = onClearLocalRecords) {
                    Text("Clear Local")
                }
                if (onShareChannelQr != null) {
                    OutlinedButton(onClick = onShareChannelQr) {
                        Text("Share QR")
                    }
                }
                OutlinedButton(onClick = onOpenJoinInvite) {
                    Text("Join Invite")
                }
            }

            // Live Mesh Telemetry (HawkNetStats)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "Mesh Telemetry",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TelemetryStatItem(
                            label = "Nearby Peers",
                            value = "${stats.nearbyPeersTotal} (${stats.nearbySameChannelPeers} shared)",
                            modifier = Modifier.weight(1f),
                        )
                        TelemetryStatItem(
                            label = "Subscribed",
                            value = "${stats.subscribedRecordCount} rec",
                            modifier = Modifier.weight(1f),
                        )
                        TelemetryStatItem(
                            label = "Relay Buffer",
                            value = "${stats.relayBufferRecordCount} (${HawkNetUiFormatter.formatBytes(stats.relayBufferBytes)})",
                            modifier = Modifier.weight(1f),
                        )
                        TelemetryStatItem(
                            label = "Relayed",
                            value = "${stats.recordsRelayedForOthers}",
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // Nearby Peers
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "Nearby Peers (${peers.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(6.dp))
                    if (peers.isEmpty()) {
                        Text(
                            text = "Scanning for Team 2713 tablets...",
                            color = Color(0xFF8E8E98),
                            fontSize = 13.sp,
                        )
                    } else {
                        peers.forEach { peer ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column {
                                    Text(
                                        text = "${peer.peerIdHex}  (${peer.rssi} dBm)",
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "Digest: ${peer.digestHex}  |  Role: ${if (peer.weInitiate) "Initiator" else "Server"}",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        color = Color(0xFFA0A0AC),
                                    )
                                }
                                val (badgeText, badgeColor) = when {
                                    peer.isSyncing -> "Syncing" to Color(0xFFF39C12)
                                    peer.isInSync -> "In Sync" to Color(0xFF2ECC71)
                                    else -> "Needs Sync" to Color(0xFFBA0C2F)
                                }
                                Box(
                                    modifier = Modifier
                                        .background(badgeColor, RoundedCornerShape(6.dp))
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = badgeText,
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Synced Records
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "Synced Records (${records.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(6.dp))
                    if (records.isEmpty()) {
                        Text(
                            text = "No records yet. Tap Create Sample Record on any tablet to test sync.",
                            color = Color(0xFF8E8E98),
                            fontSize = 13.sp,
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(records, key = { it.uuid }) { rec ->
                                // Records are immutable per UUID: parse the JSON summary once, not on every recomposition.
                                val summary = remember(rec.uuid) {
                                    SampleRecordFactory.summarize(rec.recordType, rec.jsonPayload)
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color(0xFF25252B), RoundedCornerShape(8.dp))
                                        .padding(10.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = summary,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 14.sp,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = rec.recordType,
                                            color = Color(0xFFD0D0DA),
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            modifier = Modifier
                                                .background(Color(0xFF34343D), RoundedCornerShape(4.dp))
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = if (rec.hopCount == 0) "Local" else "${rec.hopCount} hop${if (rec.hopCount == 1) "" else "s"}",
                                            color = if (rec.hopCount == 0) Color(0xFF64B5F6) else Color(0xFF2ECC71),
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 12.sp,
                                        )
                                    }
                                    Text(
                                        text = "UUID: ${rec.uuid.take(13)}...  |  Origin: ${rec.originPeerId}  |  ${rec.jsonPayload.length} B",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        color = Color(0xFFA0A0AC),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Sync Log
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(170.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF151518)),
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        text = "Sync Log",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = Color(0xFF2C2C34))
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(logs.asReversed()) { line ->
                            Text(
                                text = line,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = Color(0xFFC8C8D2),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TelemetryStatItem(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .background(Color(0xFF25252B), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            color = Color(0xFFA0A0AC),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
        )
    }
}
