package org.frc2713.hawknet.relay.ui

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.frc2713.hawknet.relay.ui.components.BrandNumeralMark

@Composable
fun OnboardingScreen(
    onGrantPermissionsAndStart: () -> Unit,
    isReplay: Boolean = false,
    onDismissReplay: () -> Unit = {},
) {
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.systemBarsPadding().wrapContentWidth(Alignment.CenterHorizontally)
                .widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            BrandNumeralMark()
            Text("HAWKNET RELAY", style = MaterialTheme.typography.displaySmall)
            Text("Help nearby scouting devices pass encrypted Records across the stands. Your phone relays them over Bluetooth, even with the screen locked.",
                style = MaterialTheme.typography.bodyMedium)
            HorizontalDivider()
            Text("Bluetooth access", style = MaterialTheme.typography.titleMedium)
            Text("Allow Nearby devices so your phone can find nearby HawkNet Peers. Every Record stays encrypted — this app can't read any team's data and never uses internet or location.",
                style = MaterialTheme.typography.bodyMedium)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Text("Notifications are optional. Allow them to see live relay status and stop relaying from your notification shade.",
                    style = MaterialTheme.typography.bodyMedium)
            }
            Button(onClick = if (isReplay) onDismissReplay else onGrantPermissionsAndStart) {
                Text(if (isReplay) "Back to dashboard" else "Enable and start relay")
            }
        }
    }
}
