package org.frc2713.hawknet.relay.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.frc2713.hawknet.relay.relay.RelayFormatters
import org.frc2713.hawknet.relay.relay.RelayUiState
import org.frc2713.hawknet.relay.ui.theme.BrandColors
import org.frc2713.hawknet.relay.ui.theme.BrandFonts

@Composable
fun StationAmbientScreen(state: RelayUiState, onExitStationView: () -> Unit, modifier: Modifier = Modifier) {
    var step by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            step = (step + 1) % 4
        }
    }
    Column(
        modifier = modifier.fillMaxSize().background(BrandColors.Black).systemBarsPadding()
            .padding(16.dp).offset(if (step < 2) 4.dp else (-4).dp, if (step % 2 == 0) 4.dp else (-4).dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            BrandNumeralMark(onDarkSurface = true)
            Text("STATION ACTIVE", style = MaterialTheme.typography.headlineSmall, color = BrandColors.LightGrey)
            Text(if (state.isSyncingAnyPeer) "Backbone · Syncing" else "Backbone · Listening",
                style = MaterialTheme.typography.titleMedium, color = BrandColors.LightTeal)
            StationCount("Nearby Peers", state.nearbyPeers.size.toString())
            StationCount("Records relayed", state.sessionRecordsRelayed.toString())
            Text("Buffer ${RelayFormatters.formatBytes(state.relayBufferBytes)} · Peer ${state.peerIdHex}",
                color = BrandColors.CoolGrey7, style = MaterialTheme.typography.bodyMedium)
            state.batteryPercent?.let {
                Text(if (state.isCharging) "$it% · Charging" else "$it% battery", color = BrandColors.CoolGrey7)
            }
        }
        TextButton(onClick = onExitStationView) { Text("Back to dashboard", color = BrandColors.LightTeal) }
    }
}

@Composable
private fun StationCount(label: String, value: String) {
    Text(value, style = MaterialTheme.typography.displaySmall.copy(fontFamily = BrandFonts.RobotoMono,
        fontStyle = androidx.compose.ui.text.font.FontStyle.Normal), color = BrandColors.LightGrey)
    Text(label, style = MaterialTheme.typography.titleSmall, color = BrandColors.CoolGrey7)
}
