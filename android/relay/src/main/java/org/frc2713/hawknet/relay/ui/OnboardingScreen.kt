package org.frc2713.hawknet.relay.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.LocationOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.TabletAndroid
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.frc2713.hawknet.relay.ui.components.BrandCalloutRail
import org.frc2713.hawknet.relay.ui.components.BrandNumeralMark
import org.frc2713.hawknet.relay.ui.components.StatusChiclet
import org.frc2713.hawknet.relay.ui.theme.BrandColors
import org.frc2713.hawknet.relay.ui.theme.BrandFonts
import org.frc2713.hawknet.relay.ui.theme.LocalBrandTokens

private const val INTRO_PAGE_COUNT = 4

@Composable
fun OnboardingScreen(
    onGrantPermissionsAndStart: () -> Unit,
    modifier: Modifier = Modifier,
    isReplay: Boolean = false,
    onDismissReplay: (() -> Unit)? = null,
) {
    val tokens = LocalBrandTokens.current
    val pagerState = rememberPagerState(pageCount = { INTRO_PAGE_COUNT })
    val scope = rememberCoroutineScope()
    val isLastPage = pagerState.currentPage == INTRO_PAGE_COUNT - 1

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Persistent RHR brand header
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    BrandNumeralMark(height = 24.dp)
                    if (!isLastPage) {
                        TextButton(
                            onClick = {
                                if (isReplay && onDismissReplay != null) {
                                    onDismissReplay()
                                } else {
                                    scope.launch { pagerState.animateScrollToPage(INTRO_PAGE_COUNT - 1) }
                                }
                            },
                            colors = ButtonDefaults.textButtonColors(contentColor = tokens.link),
                        ) {
                            Text(
                                text = if (isReplay) "CLOSE" else "SKIP",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    } else {
                        Text(
                            text = "HAWKNET RELAY",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .background(BrandColors.TrueRed),
                )
            }

            // Swipeable intro pages
            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
            ) { page ->
                when (page) {
                    0 -> WhatIsHawkNetPage()
                    1 -> HowRelayWorksPage()
                    2 -> PrivacyAndEncryptionPage()
                    else -> ReadyToJoinPage(isReplay = isReplay)
                }
            }

            // Bottom navigation: page indicator dots + Back / Next / Start controls
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    repeat(INTRO_PAGE_COUNT) { index ->
                        val active = index == pagerState.currentPage
                        Box(
                            modifier = Modifier
                                .height(6.dp)
                                .width(if (active) 24.dp else 6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(
                                    if (active) BrandColors.TrueRed else MaterialTheme.colorScheme.outlineVariant,
                                ),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (pagerState.currentPage > 0) {
                        OutlinedButton(
                            onClick = {
                                scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                            },
                            modifier = Modifier.height(52.dp),
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = tokens.link),
                        ) {
                            Text(
                                text = "Back",
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }

                    Button(
                        onClick = {
                            if (!isLastPage) {
                                scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                            } else if (isReplay && onDismissReplay != null) {
                                onDismissReplay()
                            } else {
                                onGrantPermissionsAndStart()
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp),
                        shape = RoundedCornerShape(6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = BrandColors.TrueRed,
                            contentColor = BrandColors.White,
                        ),
                    ) {
                        Text(
                            text = when {
                                !isLastPage -> "Next"
                                isReplay -> "Back to Dashboard"
                                else -> "Enable & Start Relaying"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                Text(
                    text = "Open-source by Red Hawk Robotics (FRC 2713)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun WhatIsHawkNetPage() {
    val tokens = LocalBrandTokens.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        StatusChiclet(
            text = "01 · THE VENUE MESH",
            backgroundColor = tokens.chicletInSyncBg,
            contentColor = tokens.chicletInSyncFg,
        )
        Text(
            text = "WHAT IS HAWKNET?",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = "FRC competition venues block rogue Wi-Fi hotspots in the stands, cellular reception drops during busy matches, and scanning QR codes after every match slows scouters down.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        MeshHopDiagram()

        BrandCalloutRail(railColor = tokens.calloutContextRail) {
            Text(
                text = "One shared venue-wide Bluetooth Mesh",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "HawkNet syncs scouting Records over Bluetooth Low Energy alone. Every nearby team and volunteer running HawkNet helps hop encrypted Records across the stands—no Wi-Fi, no cell service, no central server.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MeshHopDiagram() {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                DiagramNode(
                    icon = Icons.Rounded.TabletAndroid,
                    label = "Scouter",
                    sublabel = "Publishes",
                    badgeBg = MaterialTheme.colorScheme.background,
                    iconTint = MaterialTheme.colorScheme.onSurface,
                )

                MeshConnector(modifier = Modifier.weight(1f))

                DiagramNode(
                    icon = Icons.Rounded.PhoneAndroid,
                    label = "Your Phone",
                    sublabel = "Relay Peer",
                    badgeBg = BrandColors.TrueRed,
                    iconTint = BrandColors.White,
                )

                MeshConnector(modifier = Modifier.weight(1f))

                DiagramNode(
                    icon = Icons.Rounded.TabletAndroid,
                    label = "Lead Scout",
                    sublabel = "Decrypts",
                    badgeBg = MaterialTheme.colorScheme.background,
                    iconTint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = "BLE multi-hop · zero Wi-Fi · zero cellular",
                fontFamily = BrandFonts.RobotoMono,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun DiagramNode(
    icon: ImageVector,
    label: String,
    sublabel: String,
    badgeBg: Color,
    iconTint: Color,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = badgeBg,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.size(46.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = sublabel,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MeshConnector(modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier
            .height(24.dp)
            .padding(horizontal = 4.dp),
    ) {
        val y = size.height / 2f
        drawLine(
            color = BrandColors.LightTeal,
            start = Offset(0f, y),
            end = Offset(size.width, y),
            strokeWidth = 2.5.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f),
        )
    }
}

@Composable
private fun HowRelayWorksPage() {
    val tokens = LocalBrandTokens.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        StatusChiclet(
            text = "02 · HOW THIS APP WORKS",
            backgroundColor = tokens.chicletInSyncBg,
            contentColor = tokens.chicletInSyncFg,
        )
        Text(
            text = "POCKET OR PIT STATION",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = "Install HawkNet Relay on mentor phones, parent phones, or spare pit tablets to bridge dead zones across the stands.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        IntroFeatureCard(
            icon = Icons.Rounded.Sensors,
            railColor = tokens.calloutRuleRail,
            title = "Automatic BLE Gossip Sync",
            description = "Peers advertise a compact 7-byte State Digest. When a nearby tablet has new Records, a short BLE Sync Session pulls them into your Relay Buffer and forwards them on the next encounter.",
        )
        IntroFeatureCard(
            icon = Icons.Rounded.BatteryChargingFull,
            railColor = tokens.calloutContextRail,
            title = "Pocket Mode & Dedicated Station Mode",
            description = "Runs screen-off in your pocket and auto-pauses below your battery floor (default 20%). Plug in a spare device and enable Station Mode for an always-on Backbone bridge.",
        )
        IntroFeatureCard(
            icon = Icons.Rounded.Memory,
            railColor = tokens.calloutContextRail,
            title = "32 MB Bounded, Self-Cleaning Buffer",
            description = "Holds up to 32 MB total (4 MB per Channel) so data survives a full competition day, then expires automatically after each publisher's TTL (up to 24 hours).",
        )
    }
}

@Composable
private fun PrivacyAndEncryptionPage() {
    val tokens = LocalBrandTokens.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        StatusChiclet(
            text = "03 · ZERO-KNOWLEDGE PRIVACY",
            backgroundColor = tokens.chicletSyncingBg,
            contentColor = tokens.chicletSyncingFg,
        )
        Text(
            text = "BLIND BY DESIGN",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = "Teams can trust any volunteer Relay Peer because every Record is sealed inside an encrypted Envelope before it ever leaves the scouter's tablet.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        IntroFeatureCard(
            icon = Icons.Rounded.Lock,
            railColor = tokens.calloutRuleRail,
            title = "End-to-End Encrypted (AES-256-GCM)",
            description = "This Relay Peer subscribes to zero Channels and holds zero decryption keys. It sees only an opaque routing Envelope—never a team's scouting data.",
        )
        IntroFeatureCard(
            icon = Icons.Rounded.WifiOff,
            railColor = tokens.calloutRuleRail,
            title = "Zero Internet Permission",
            description = "HawkNet Relay does not declare Android's INTERNET permission. It is physically incapable of contacting any server or uploading analytics.",
        )
        IntroFeatureCard(
            icon = Icons.Rounded.LocationOff,
            railColor = tokens.calloutContextRail,
            title = "Zero Location Tracking",
            description = "Uses Android 12+ Bluetooth scanning with neverForLocation and a random 4-byte Peer ID. GPS and personal info are never requested.",
        )
    }
}

@Composable
private fun ReadyToJoinPage(isReplay: Boolean) {
    val tokens = LocalBrandTokens.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        StatusChiclet(
            text = "04 · GET STARTED",
            backgroundColor = tokens.chicletSyncingBg,
            contentColor = tokens.chicletSyncingFg,
        )
        Text(
            text = "JOIN THE VENUE MESH",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = if (isReplay) {
                "Your device is ready to act as an offline Relay Peer. Toggle relaying anytime from the dashboard or the status notification."
            } else {
                "Android will ask for two permissions so your device can relay encrypted Records reliably while your screen is locked:"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        IntroFeatureCard(
            icon = Icons.Rounded.Bluetooth,
            railColor = tokens.calloutContextRail,
            title = "Bluetooth (Nearby Devices)",
            description = "Discovers nearby HawkNet Peers and exchanges encrypted Records over BLE. Location permission is never requested.",
        )
        IntroFeatureCard(
            icon = Icons.Rounded.NotificationsActive,
            railColor = tokens.calloutContextRail,
            title = "Silent Status Notification",
            description = "Shows live Peer and Record counts while relaying in your pocket, with a one-tap Stop button whenever you want to pause.",
        )
    }
}

@Composable
private fun IntroFeatureCard(
    icon: ImageVector,
    railColor: Color,
    title: String,
    description: String,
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
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
