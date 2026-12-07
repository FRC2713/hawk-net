package org.frc2713.hawknet.relay.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.frc2713.hawknet.relay.relay.RelayRunStatus
import org.frc2713.hawknet.relay.ui.theme.BrandColors
import org.frc2713.hawknet.relay.ui.theme.BrandFonts

@Composable
fun MeshPulseRing(
    status: RelayRunStatus,
    isSyncing: Boolean,
    nearbyPeerCount: Int,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isActive = status == RelayRunStatus.ACTIVE
    val isPaused = status == RelayRunStatus.PAUSED_LOW_BATTERY ||
        status == RelayRunStatus.PAUSED_BLUETOOTH_OFF

    val ringAccent by animateColorAsState(
        targetValue = when {
            isActive && isSyncing -> BrandColors.LightTeal
            isActive -> BrandColors.TrueRed
            isPaused -> BrandColors.CoolGrey7
            else -> MaterialTheme.colorScheme.outline
        },
        animationSpec = tween(400),
        label = "pulseAccent",
    )

    val infiniteTransition = rememberInfiniteTransition(label = "meshPulse")
    val pulseA by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isSyncing) 1600 else 3200,
                easing = LinearEasing,
            ),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseA",
    )
    val pulseB by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isSyncing) 1600 else 3200,
                delayMillis = if (isSyncing) 800 else 1600,
                easing = LinearEasing,
            ),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseB",
    )
    val breathe by infiniteTransition.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.03f,
        animationSpec = infiniteRepeatable(
            animation = tween(2200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breathe",
    )

    val actionDescription = if (isActive || isPaused) "Stop HawkNet Relay" else "Start HawkNet Relay"

    Box(
        modifier = modifier.size(228.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(228.dp)) {
            val baseRadius = size.minDimension * 0.32f
            val maxRadius = size.minDimension * 0.49f

            // Subtle static guide ring
            drawCircle(
                color = ringAccent.copy(alpha = if (isActive) 0.24f else 0.22f),
                radius = maxRadius * 0.86f,
                style = Stroke(width = 1.5.dp.toPx()),
            )

            if (isActive) {
                val rA = baseRadius + (maxRadius - baseRadius) * pulseA
                val alphaA = (1f - pulseA) * (if (isSyncing) 0.56f else 0.38f)
                drawCircle(
                    color = ringAccent.copy(alpha = alphaA),
                    radius = rA,
                    style = Stroke(width = 2.dp.toPx()),
                )

                val rB = baseRadius + (maxRadius - baseRadius) * pulseB
                val alphaB = (1f - pulseB) * (if (isSyncing) 0.48f else 0.30f)
                drawCircle(
                    color = ringAccent.copy(alpha = alphaB),
                    radius = rB,
                    style = Stroke(width = 2.dp.toPx()),
                )

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            ringAccent.copy(alpha = 0.20f),
                            Color.Transparent,
                        ),
                        radius = baseRadius * 1.45f * breathe,
                    ),
                    radius = baseRadius * 1.45f * breathe,
                )
            }
        }

        // True Red fill with White text (6.6:1 contrast) when active in both light and dark themes.
        val buttonBg = if (isActive) {
            BrandColors.TrueRed
        } else {
            MaterialTheme.colorScheme.surface
        }
        val buttonContentPrimary = if (isActive) {
            BrandColors.White
        } else {
            MaterialTheme.colorScheme.onSurface
        }
        val buttonContentSecondary = if (isActive) {
            BrandColors.White.copy(alpha = 0.90f)
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
        val buttonBorder = when {
            isActive && isSyncing -> BrandColors.LightTeal
            isActive -> BrandColors.TrueRed
            isPaused -> BrandColors.CoolGrey7
            else -> BrandColors.TrueRed
        }

        Box(
            modifier = Modifier
                .size(148.dp)
                .shadow(
                    elevation = if (isActive) 10.dp else 3.dp,
                    shape = CircleShape,
                    ambientColor = ringAccent,
                    spotColor = ringAccent,
                )
                .clip(CircleShape)
                .background(buttonBg)
                .border(
                    width = if (isActive && isSyncing) 3.dp else 2.dp,
                    color = buttonBorder,
                    shape = CircleShape,
                )
                .semantics { contentDescription = actionDescription }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClick = onToggle,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                val icon = when (status) {
                    RelayRunStatus.ACTIVE -> Icons.Rounded.Sensors
                    RelayRunStatus.PAUSED_LOW_BATTERY -> Icons.Rounded.BatteryAlert
                    RelayRunStatus.PAUSED_BLUETOOTH_OFF -> Icons.Rounded.BluetoothDisabled
                    RelayRunStatus.STOPPED, RelayRunStatus.NEEDS_PERMISSIONS -> Icons.Rounded.PowerSettingsNew
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isActive) {
                        BrandColors.White
                    } else if (isPaused) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        BrandColors.TrueRed
                    },
                    modifier = Modifier.size(34.dp),
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = when {
                        isActive && isSyncing -> "SYNCING"
                        isActive -> "RELAYING"
                        status == RelayRunStatus.PAUSED_LOW_BATTERY -> "PAUSED"
                        status == RelayRunStatus.PAUSED_BLUETOOTH_OFF -> "BT OFF"
                        else -> "START RELAY"
                    },
                    fontFamily = BrandFonts.Barlow,
                    fontWeight = FontWeight.Bold,
                    fontStyle = FontStyle.Italic,
                    fontSize = 15.sp,
                    letterSpacing = 0.6.sp,
                    color = buttonContentPrimary,
                )
                Text(
                    text = when {
                        isActive && nearbyPeerCount > 0 -> "$nearbyPeerCount nearby"
                        isActive -> "Scanning Mesh"
                        isPaused -> "Tap to stop"
                        else -> "Tap to join Mesh"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = buttonContentSecondary,
                )
            }
        }
    }
}
