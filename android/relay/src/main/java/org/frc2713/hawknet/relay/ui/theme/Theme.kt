package org.frc2713.hawknet.relay.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.frc2713.hawknet.relay.R

/**
 * Red Hawk Robotics (FRC Team 2713) primitive palette.
 * Source: FRC2713/hawk-brand brand/tokens.json (commit 5e7e99ed61cb263f0626428bae1e26e73598a6c0).
 */
object BrandColors {
    val TrueRed = Color(0xFFBA0C2F)
    val ToneRed = Color(0xFFC91F43)
    val Charcoal = Color(0xFF333333)
    val Black = Color(0xFF000000)
    val CoolGrey7 = Color(0xFFA3A19E)
    val LightGrey = Color(0xFFF2F2F2)
    val White = Color(0xFFFFFFFF)
    val LightTeal = Color(0xFF5FC7BA)

    // Hawk apps dark surface ramp
    val DarkPage = Color(0xFF141414)
    val DarkCard = Color(0xFF1E1E1E)
    val DarkMuted = Color(0xFF2A2A2A)
}

object BrandFonts {
    val BarlowCondensed = FontFamily(
        Font(R.font.barlow_condensed_bold_italic, FontWeight.Bold, FontStyle.Italic),
    )

    val Barlow = FontFamily(
        Font(R.font.barlow_regular, FontWeight.Normal),
        Font(R.font.barlow_semibold, FontWeight.SemiBold),
        Font(R.font.barlow_bold, FontWeight.Bold),
        Font(R.font.barlow_bold_italic, FontWeight.Bold, FontStyle.Italic),
    )

    val OpenSans = FontFamily(
        Font(R.font.open_sans_regular, FontWeight.Normal),
        Font(R.font.open_sans_semibold, FontWeight.SemiBold),
    )

    // Numeric figures only, with tabular numerals (fontFeatureSettings = "tnum").
    val RobotoMono = FontFamily(
        Font(R.font.roboto_mono_regular, FontWeight.Normal),
        Font(R.font.roboto_mono_bold, FontWeight.Bold),
    )
}

@Immutable
data class BrandTokens(
    val isDark: Boolean,
    val link: Color,
    val emphasisText: Color,
    val calloutBackground: Color,
    val calloutRuleRail: Color,
    val calloutContextRail: Color,
    val chicletSyncingBg: Color,
    val chicletSyncingFg: Color,
    val chicletInSyncBg: Color,
    val chicletInSyncFg: Color,
    val chicletPendingBg: Color,
    val chicletPendingFg: Color,
)

private val LightBrandTokens = BrandTokens(
    isDark = false,
    link = BrandColors.TrueRed,
    emphasisText = BrandColors.TrueRed,
    calloutBackground = BrandColors.LightGrey,
    calloutRuleRail = BrandColors.TrueRed,
    calloutContextRail = BrandColors.LightTeal,
    chicletSyncingBg = BrandColors.TrueRed,
    chicletSyncingFg = BrandColors.White,
    chicletInSyncBg = BrandColors.LightTeal,
    chicletInSyncFg = BrandColors.Charcoal,
    chicletPendingBg = BrandColors.CoolGrey7,
    chicletPendingFg = BrandColors.Charcoal,
)

private val DarkBrandTokens = BrandTokens(
    isDark = true,
    link = BrandColors.LightTeal,
    emphasisText = BrandColors.LightTeal,
    calloutBackground = BrandColors.DarkMuted,
    calloutRuleRail = BrandColors.TrueRed,
    calloutContextRail = BrandColors.LightTeal,
    chicletSyncingBg = BrandColors.TrueRed,
    chicletSyncingFg = BrandColors.White,
    chicletInSyncBg = BrandColors.LightTeal,
    chicletInSyncFg = BrandColors.Charcoal,
    chicletPendingBg = BrandColors.CoolGrey7,
    chicletPendingFg = BrandColors.Charcoal,
)

val LocalBrandTokens = staticCompositionLocalOf { DarkBrandTokens }

private val DarkColorScheme = darkColorScheme(
    primary = BrandColors.TrueRed,
    onPrimary = BrandColors.White,
    primaryContainer = Color(0xFF3A0A14),
    onPrimaryContainer = BrandColors.White,
    secondary = BrandColors.LightTeal,
    onSecondary = BrandColors.Charcoal,
    secondaryContainer = BrandColors.DarkMuted,
    onSecondaryContainer = BrandColors.LightTeal,
    tertiary = BrandColors.CoolGrey7,
    onTertiary = BrandColors.Charcoal,
    background = BrandColors.DarkPage,
    onBackground = BrandColors.LightGrey,
    surface = BrandColors.DarkCard,
    surfaceContainerHigh = BrandColors.DarkMuted,
    onSurface = BrandColors.LightGrey,
    surfaceVariant = BrandColors.DarkMuted,
    onSurfaceVariant = BrandColors.CoolGrey7,
    outline = BrandColors.CoolGrey7,
    outlineVariant = BrandColors.Charcoal,
)

private val LightColorScheme = lightColorScheme(
    primary = BrandColors.TrueRed,
    onPrimary = BrandColors.White,
    primaryContainer = BrandColors.LightGrey,
    onPrimaryContainer = BrandColors.TrueRed,
    secondary = BrandColors.LightTeal,
    onSecondary = BrandColors.Charcoal,
    secondaryContainer = BrandColors.LightGrey,
    onSecondaryContainer = BrandColors.Charcoal,
    tertiary = BrandColors.CoolGrey7,
    onTertiary = BrandColors.Charcoal,
    background = BrandColors.White,
    onBackground = BrandColors.Charcoal,
    surface = BrandColors.LightGrey,
    surfaceContainerHigh = BrandColors.LightGrey,
    onSurface = BrandColors.Charcoal,
    surfaceVariant = BrandColors.LightGrey,
    // Charcoal at 80% keeps >= 6:1 WCAG AA contrast on White and Light Grey without introducing new hues.
    onSurfaceVariant = BrandColors.Charcoal.copy(alpha = 0.80f),
    outline = BrandColors.Charcoal,
    outlineVariant = BrandColors.CoolGrey7.copy(alpha = 0.65f),
)

private val RelayTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = BrandFonts.BarlowCondensed,
        fontStyle = FontStyle.Italic,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 32.sp,
        letterSpacing = 0.5.sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = BrandFonts.Barlow,
        fontStyle = FontStyle.Italic,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = 0.4.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = BrandFonts.Barlow,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = BrandFonts.Barlow,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = BrandFonts.OpenSans,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = BrandFonts.Barlow,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.6.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = BrandFonts.OpenSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 15.sp,
    ),
)

@Composable
fun HawkNetRelayTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val tokens = if (darkTheme) DarkBrandTokens else LightBrandTokens
    CompositionLocalProvider(LocalBrandTokens provides tokens) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
            typography = RelayTypography,
            content = content,
        )
    }
}
