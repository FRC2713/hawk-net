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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.LocationOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import org.frc2713.hawknet.relay.BuildConfig
import org.frc2713.hawknet.relay.ui.components.BrandCalloutRail
import org.frc2713.hawknet.relay.ui.components.BrandNumeralMark
import org.frc2713.hawknet.relay.ui.theme.BrandFonts
import org.frc2713.hawknet.relay.ui.theme.LocalBrandTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrivacySheet(
    peerIdHex: String,
    onReplayIntro: () -> Unit,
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "PRIVACY & HOW IT WORKS",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = "HawkNet Relay turns your phone into a blind Bluetooth Low Energy Relay Peer so FRC teams can pass encrypted scouting Records across the stands without Wi-Fi or cell service.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            GuaranteeRow(
                icon = Icons.Rounded.WifiOff,
                railColor = tokens.calloutRuleRail,
                title = "Zero Internet Permission",
                body = "This app does not request Android's INTERNET permission. It is physically incapable of sending data to any server.",
            )
            GuaranteeRow(
                icon = Icons.Rounded.Lock,
                railColor = tokens.calloutRuleRail,
                title = "End-to-End Encrypted (AES-256-GCM)",
                body = "Records are sealed inside each team's private Channel. This Relay Peer holds no Channel keys and cannot read any payload.",
            )
            GuaranteeRow(
                icon = Icons.Rounded.LocationOff,
                railColor = tokens.calloutRuleRail,
                title = "Zero Location Permission",
                body = "Uses Android 12+ Bluetooth scanning with neverForLocation. Your GPS and location are never requested.",
            )
            GuaranteeRow(
                icon = Icons.Rounded.Bluetooth,
                railColor = tokens.calloutContextRail,
                title = "Automatic Expiration",
                body = "Cached Records expire automatically according to each publisher's TTL (up to 24 hours) and are stored in a 32 MB bounded Relay Buffer.",
            )

            Spacer(modifier = Modifier.height(4.dp))
            OutlinedButton(
                onClick = {
                    onDismiss()
                    onReplayIntro()
                },
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = tokens.link),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "View Intro Walkthrough",
                    style = MaterialTheme.typography.titleSmall,
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                BrandNumeralMark(
                    height = 24.dp,
                    onDarkSurface = tokens.isDark,
                )
                Text(
                    text = "Red Hawk Robotics (FRC 2713) · v${BuildConfig.VERSION_NAME} · Peer $peerIdHex",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = BrandFonts.RobotoMono,
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun GuaranteeRow(
    icon: ImageVector,
    railColor: Color,
    title: String,
    body: String,
) {
    BrandCalloutRail(railColor = railColor) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = railColor,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
