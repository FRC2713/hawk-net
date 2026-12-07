package org.frc2713.hawknet.relay.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.frc2713.hawknet.relay.R
import org.frc2713.hawknet.relay.relay.RelayFormatters
import org.frc2713.hawknet.relay.relay.RelayUiState
import org.frc2713.hawknet.relay.ui.theme.BrandColors
import org.frc2713.hawknet.relay.ui.theme.BrandFonts
import kotlin.math.roundToInt

/**
 * OLED-friendly dim ambient screen for Dedicated Station Mode.
 * Features a classic DVD-style bouncing Red Hawk Robotics 2713 mark that turns True Red
 * and pulses whenever a Record is relayed, plus burn-in-safe shifting telemetry.
 */
@Composable
fun StationAmbientScreen(
    state: RelayUiState,
    onExitStationView: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var shiftStep by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            shiftStep = (shiftStep + 1) % 4
        }
    }

    val offsetX = when (shiftStep) {
        0 -> (-6).dp
        1 -> 6.dp
        2 -> 4.dp
        else -> (-4).dp
    }
    val offsetY = when (shiftStep) {
        0 -> (-8).dp
        1 -> (-4).dp
        2 -> 8.dp
        else -> 4.dp
    }

    // Trigger True Red flash + uniform scale pulse whenever a Record is relayed.
    var lastRelayedCount by remember { mutableLongStateOf(state.sessionRecordsRelayed) }
    val pulseScale = remember { Animatable(1f) }
    val redIntensity = remember { Animatable(0f) }
    val ringProgress = remember { Animatable(1f) }

    LaunchedEffect(state.sessionRecordsRelayed) {
        if (state.sessionRecordsRelayed > lastRelayedCount) {
            lastRelayedCount = state.sessionRecordsRelayed
            launch {
                pulseScale.snapTo(1f)
                pulseScale.animateTo(
                    targetValue = 1.22f,
                    animationSpec = tween(durationMillis = 130, easing = LinearOutSlowInEasing),
                )
                pulseScale.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 720, easing = FastOutSlowInEasing),
                )
            }
            launch {
                redIntensity.snapTo(1f)
                delay(260L)
                redIntensity.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 700, easing = FastOutSlowInEasing),
                )
            }
            launch {
                ringProgress.snapTo(0f)
                ringProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 820, easing = LinearOutSlowInEasing),
                )
            }
        } else if (state.sessionRecordsRelayed < lastRelayedCount) {
            lastRelayedCount = state.sessionRecordsRelayed
        }
    }

    val dimText = BrandColors.LightGrey.copy(alpha = 0.72f)
    val dimAccent = BrandColors.LightTeal.copy(alpha = 0.78f)
    val subtleLabel = BrandColors.CoolGrey7.copy(alpha = 0.85f)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(BrandColors.Black)
            .systemBarsPadding(),
    ) {
        val density = LocalDensity.current
        val logoHeightDp = 44.dp
        val logoAspectRatio = 849.61f / 247.09f
        val logoWidthDp = logoHeightDp * logoAspectRatio
        val edgePaddingDp = 16.dp

        val maxWidthPx = with(density) { (maxWidth - edgePaddingDp * 2).toPx() }.coerceAtLeast(0f)
        val maxHeightPx = with(density) { (maxHeight - edgePaddingDp * 2).toPx() }.coerceAtLeast(0f)
        val logoWidthPx = with(density) { logoWidthDp.toPx() }
        val logoHeightPx = with(density) { logoHeightDp.toPx() }
        val edgePaddingPx = with(density) { edgePaddingDp.toPx() }
        val speedPxPerSec = with(density) { 82.dp.toPx() }

        val boundX = (maxWidthPx - logoWidthPx).coerceAtLeast(0f)
        val boundY = (maxHeightPx - logoHeightPx).coerceAtLeast(0f)

        var posX by remember(boundX) { mutableFloatStateOf(boundX * 0.22f) }
        var posY by remember(boundY) { mutableFloatStateOf(boundY * 0.16f) }

        LaunchedEffect(boundX, boundY, speedPxPerSec) {
            if (boundX <= 0f || boundY <= 0f) return@LaunchedEffect
            var vx = speedPxPerSec
            var vy = speedPxPerSec
            var lastFrameNanos = 0L

            while (true) {
                withFrameNanos { frameNanos ->
                    if (lastFrameNanos != 0L) {
                        val dt = ((frameNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                        var nextX = posX + vx * dt
                        var nextY = posY + vy * dt

                        if (nextX <= 0f) {
                            nextX = -nextX
                            vx = kotlin.math.abs(vx)
                        } else if (nextX >= boundX) {
                            nextX = boundX - (nextX - boundX)
                            vx = -kotlin.math.abs(vx)
                        }

                        if (nextY <= 0f) {
                            nextY = -nextY
                            vy = kotlin.math.abs(vy)
                        } else if (nextY >= boundY) {
                            nextY = boundY - (nextY - boundY)
                            vy = -kotlin.math.abs(vy)
                        }

                        posX = nextX.coerceIn(0f, boundX)
                        posY = nextY.coerceIn(0f, boundY)
                    }
                    lastFrameNanos = frameNanos
                }
            }
        }

        // Center telemetry column (burn-in-safe 60s shift)
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(24.dp)
                .offset(x = offsetX, y = offsetY),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Surface(
                color = BrandColors.Charcoal.copy(alpha = 0.72f),
                shape = RoundedCornerShape(4.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(
                                if (state.isSyncingAnyPeer) BrandColors.LightTeal else BrandColors.TrueRed,
                            ),
                    )
                    Text(
                        text = if (state.isSyncingAnyPeer) {
                            "STATION · BACKBONE · SYNCING"
                        } else {
                            "STATION · BACKBONE · ACTIVE"
                        },
                        fontFamily = BrandFonts.Barlow,
                        color = if (state.isSyncingAnyPeer) dimAccent else dimText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp,
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = state.nearbyPeers.size.toString(),
                        style = TextStyle(
                            fontFamily = BrandFonts.RobotoMono,
                            fontWeight = FontWeight.Bold,
                            fontSize = 56.sp,
                            fontFeatureSettings = "tnum",
                        ),
                        color = dimText,
                    )
                    Text(
                        text = "NEARBY PEERS",
                        fontFamily = BrandFonts.Barlow,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        letterSpacing = 1.sp,
                        color = subtleLabel,
                    )
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = state.sessionRecordsRelayed.toString(),
                        style = TextStyle(
                            fontFamily = BrandFonts.RobotoMono,
                            fontWeight = FontWeight.Bold,
                            fontSize = 56.sp,
                            fontFeatureSettings = "tnum",
                        ),
                        color = if (redIntensity.value > 0.15f) BrandColors.TrueRed else dimAccent,
                    )
                    Text(
                        text = "RECORDS PASSED",
                        fontFamily = BrandFonts.Barlow,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        letterSpacing = 1.sp,
                        color = subtleLabel,
                    )
                }
            }

            val batteryText = buildString {
                state.batteryPercent?.let { append("$it%") }
                if (state.isCharging) {
                    if (isNotEmpty()) append(" · ")
                    append("Charging")
                }
            }
            Text(
                text = listOfNotNull(
                    "Buffer ${RelayFormatters.formatBytes(state.relayBufferBytes)} / 32 MB",
                    batteryText.takeIf { it.isNotEmpty() },
                    "Peer ${state.peerIdHex}",
                ).joinToString("  ·  "),
                style = TextStyle(
                    fontSize = 12.sp,
                    fontFamily = BrandFonts.RobotoMono,
                    fontFeatureSettings = "tnum",
                ),
                color = subtleLabel,
            )

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedButton(
                onClick = onExitStationView,
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(1.dp, BrandColors.Charcoal),
            ) {
                Text(
                    text = "Show Full Dashboard",
                    fontFamily = BrandFonts.Barlow,
                    fontWeight = FontWeight.SemiBold,
                    color = dimText,
                )
            }
        }

        // DVD-style bouncing RHR 2713 logo with True Red packet-relay pulse
        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = (edgePaddingPx + posX).roundToInt(),
                        y = (edgePaddingPx + posY).roundToInt(),
                    )
                }
                .width(logoWidthDp)
                .height(logoHeightDp),
            contentAlignment = Alignment.Center,
        ) {
            val ringT = ringProgress.value
            if (ringT < 1f) {
                Canvas(modifier = Modifier.size(logoWidthDp * 1.4f)) {
                    val maxRadius = size.minDimension * 0.5f
                    val minRadius = maxRadius * 0.35f
                    val radius = minRadius + (maxRadius - minRadius) * ringT
                    drawCircle(
                        color = BrandColors.TrueRed.copy(alpha = (1f - ringT) * 0.60f),
                        radius = radius,
                        style = Stroke(width = 2.5.dp.toPx()),
                    )
                }
            }

            val scale = pulseScale.value
            val redAlpha = redIntensity.value

            // Unmodified supplied white 2713 mark (idle dim state)
            Image(
                painter = painterResource(id = R.drawable.ic_brand_2713_white),
                contentDescription = "Team 2713 Red Hawk Robotics",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                    }
                    .alpha((1f - redAlpha) * 0.72f),
            )

            // Unmodified supplied True Red (#BA0C2F) 2713 mark (packet relay flash)
            if (redAlpha > 0.01f) {
                Image(
                    painter = painterResource(id = R.drawable.ic_brand_2713_red),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                        }
                        .alpha(redAlpha),
                )
            }
        }
    }
}
