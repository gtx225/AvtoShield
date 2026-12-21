package ru.avtoshield.vpn.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDark = Color(0xFF090F13)
val SurfaceDark = Color(0xFF111C22)
val SurfaceVariantDark = Color(0xFF1A2A32)
val BorderDark = Color(0xFF2B4049)
val Emerald = Color(0xFF57E6C1)
val EmeraldSoft = Color(0xFF103D37)
val Amber = Color(0xFFFFCA78)
val AmberSoft = Color(0xFF48321D)
val Indigo = Color(0xFFAAB9FF)
val IndigoSoft = Color(0xFF252F54)
val Rose = Color(0xFFFF8594)
val RoseSoft = Color(0xFF4C0519)
val TextPrimary = Color(0xFFF1F5F9)
val TextSecondary = Color(0xFFA6BAC4)

private val AvtoShieldColors = darkColorScheme(
    primary = Emerald,
    onPrimary = Color(0xFF052E16),
    primaryContainer = EmeraldSoft,
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = Indigo,
    onSecondary = BgDark,
    secondaryContainer = IndigoSoft,
    onSecondaryContainer = Color(0xFFC7D2FE),
    tertiary = Amber,
    onTertiary = Color(0xFF1C1917),
    tertiaryContainer = AmberSoft,
    onTertiaryContainer = Color(0xFFFDE68A),
    error = Rose,
    onError = BgDark,
    errorContainer = RoseSoft,
    background = BgDark,
    onBackground = TextPrimary,
    surface = SurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceVariantDark,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = BgDark,
    surfaceContainerLow = SurfaceDark,
    surfaceContainer = SurfaceDark,
    surfaceContainerHigh = SurfaceVariantDark,
    surfaceContainerHighest = SurfaceVariantDark,
    outlineVariant = BorderDark,
    outline = TextSecondary
)

@Composable
fun AvtoShieldTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AvtoShieldColors,
        content = content
    )
}
