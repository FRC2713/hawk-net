package org.frc2713.hawknet.relay.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.frc2713.hawknet.relay.R
import org.frc2713.hawknet.relay.ui.theme.BrandFonts
import org.frc2713.hawknet.relay.ui.theme.LocalBrandTokens

/**
 * Renders the unmodified 2713 numeral mark from FRC2713/hawk-brand.
 * Enforces the minimum 24dp height and half-height clear space on all four sides (BRAND.md §9).
 */
@Composable
fun BrandNumeralMark(
    modifier: Modifier = Modifier,
    height: Dp = 24.dp,
    onDarkSurface: Boolean = LocalBrandTokens.current.isDark,
) {
    val safeHeight = if (height < 24.dp) 24.dp else height
    val clearSpace = safeHeight / 2
    val aspectRatio = 849.61f / 247.09f
    val drawableRes = if (onDarkSurface) {
        R.drawable.ic_brand_2713_white
    } else {
        R.drawable.ic_brand_2713_red
    }

    Box(
        modifier = modifier.padding(clearSpace),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = drawableRes),
            contentDescription = "Team 2713 Red Hawk Robotics",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .height(safeHeight)
                .width(safeHeight * aspectRatio),
        )
    }
}

/**
 * Red Hawk Robotics status chiclet (BRAND.md §7):
 * crisp corners, Barlow Bold uppercase, 3/8dp padding.
 */
@Composable
fun StatusChiclet(
    text: String,
    backgroundColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(2.dp),
        color = backgroundColor,
        modifier = modifier,
    ) {
        Text(
            text = text.uppercase(),
            fontFamily = BrandFonts.Barlow,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            letterSpacing = 0.8.sp,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/**
 * Red Hawk Robotics callout rail (BRAND.md §7):
 * Light Grey (#F2F2F2) / dark muted panel, 4dp left rail (True Red for rules/warnings,
 * Light Teal for context), 12/14dp padding.
 */
@Composable
fun BrandCalloutRail(
    railColor: Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val tokens = LocalBrandTokens.current
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = tokens.calloutBackground,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .fillMaxHeight()
                    .background(railColor),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                content()
            }
        }
    }
}
