package ru.avtoshield.vpn.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDark = Color(0xFF0A0E17)
val SurfaceDark = Color(0xFF111827)
val SurfaceVariantDark = Color(0xFF1B2436)
val BorderDark = Color(0xFF26324A)
val Emerald = Color(0xFF10B981)
val EmeraldSoft = Color(0xFF064E3B)
val Amber = Color(0xFFF59E0B)
val AmberSoft = Color(0xFF451A03)
val Indigo = Color(0xFF6366F1)
val IndigoSoft = Color(0xFF1E1B4B)
val Rose = Color(0xFFF43F5E)
val RoseSoft = Color(0xFF4C0519)
val TextPrimary = Color(0xFFF1F5F9)
val TextSecondary = Color(0xFF94A3B8)

private val AvtoShieldColors = darkColorScheme(
    primary = Emerald,
    onPrimary = Color(0xFF052E16),
    primaryContainer = EmeraldSoft,
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = Indigo,
    onSecondary = Color.White,
    secondaryContainer = IndigoSoft,
    onSecondaryContainer = Color(0xFFC7D2FE),
    tertiary = Amber,
    onTertiary = Color(0xFF1C1917),
    tertiaryContainer = AmberSoft,
    onTertiaryContainer = Color(0xFFFDE68A),
    error = Rose,
    onError = Color.White,
    errorContainer = RoseSoft,
    background = BgDark,
    onBackground = TextPrimary,
    surface = SurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceVariantDark,
    onSurfaceVariant = TextSecondary,
    outline = BorderDark
)

@Composable
fun AvtoShieldTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AvtoShieldColors,
        content = content
    )
}
