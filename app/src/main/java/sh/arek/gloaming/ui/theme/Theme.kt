package sh.arek.gloaming.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider

private fun Palette.toColorScheme(dark: Boolean): ColorScheme =
    if (dark) {
        darkColorScheme(
            primary = accent,
            onPrimary = onAccent,
            secondary = accent,
            onSecondary = onAccent,
            tertiary = accent,
            onTertiary = onAccent,
            background = ground,
            onBackground = text,
            surface = ground,
            onSurface = text,
            surfaceVariant = raised,
            onSurfaceVariant = muted,
            surfaceContainerLow = raised,
            surfaceContainer = raised,
            surfaceContainerHigh = raised,
            outline = line,
            outlineVariant = line,
            error = alarm,
            onError = onAccent,
        )
    } else {
        lightColorScheme(
            primary = accent,
            onPrimary = onAccent,
            secondary = accent,
            onSecondary = onAccent,
            tertiary = accent,
            onTertiary = onAccent,
            background = ground,
            onBackground = text,
            surface = ground,
            onSurface = text,
            surfaceVariant = raised,
            onSurfaceVariant = muted,
            surfaceContainerLow = raised,
            surfaceContainer = raised,
            surfaceContainerHigh = raised,
            outline = line,
            outlineVariant = line,
            error = alarm,
            onError = onAccent,
        )
    }

/**
 * Red on black, for use outside in the dark.
 *
 * Dark adaptation takes twenty to thirty minutes to build and one glance at a
 * white screen to lose. This removes the green and blue channels entirely
 * rather than dimming or tinting: a dimmed white screen still emits across the
 * spectrum, and rod cells are nearly blind only above about 620 nm.
 *
 * Surfaces are pure black, which on the OLED panels these phones use means
 * those pixels are simply off - no glow at all when the app is open on a
 * hillside.
 */
internal val NightColorScheme = darkColorScheme(
    primary = NightRed,
    onPrimary = NightBlack,
    secondary = NightRedDim,
    onSecondary = NightBlack,
    tertiary = NightRedDim,
    onTertiary = NightBlack,
    background = NightBlack,
    onBackground = NightRed,
    surface = NightBlack,
    onSurface = NightRed,
    surfaceVariant = NightBlack,
    onSurfaceVariant = NightRedDim,
    outline = NightRedFaint,
    outlineVariant = NightRedFaint,
    error = NightRed,
    onError = NightBlack,

    // Every role, not only the ones this app names. Material fills in what is
    // left out, in lavender and grey, and its own components draw with roles
    // nothing here ever mentions: a segmented button's chosen half and a
    // progress bar's track are secondaryContainer, a card is
    // surfaceContainerHighest, the pull-to-refresh disc surfaceContainerHigh.
    // NightVisionTest walks the whole scheme, so a role a later Material adds
    // fails there rather than on a hillside.
    //
    // A container is something chosen or filled, and has to show: the faintest
    // red, with full red on it.
    primaryContainer = NightRedFaint,
    onPrimaryContainer = NightRed,
    secondaryContainer = NightRedFaint,
    onSecondaryContainer = NightRed,
    tertiaryContainer = NightRedFaint,
    onTertiaryContainer = NightRed,
    errorContainer = NightRedFaint,
    onErrorContainer = NightRed,
    inversePrimary = NightRed,
    inverseSurface = NightRedFaint,
    inverseOnSurface = NightRed,
    primaryFixed = NightRedFaint,
    primaryFixedDim = NightRedFaint,
    onPrimaryFixed = NightRed,
    onPrimaryFixedVariant = NightRedDim,
    secondaryFixed = NightRedFaint,
    secondaryFixedDim = NightRedFaint,
    onSecondaryFixed = NightRed,
    onSecondaryFixedVariant = NightRedDim,
    tertiaryFixed = NightRedFaint,
    tertiaryFixedDim = NightRedFaint,
    onTertiaryFixed = NightRed,
    onTertiaryFixedVariant = NightRedDim,

    // Anything a layout sits on is unlit, however raised Material thinks it
    // is, and nothing is tinted for elevation: a card three shades above black
    // is most of the screen glowing.
    surfaceTint = NightBlack,
    surfaceBright = NightBlack,
    surfaceDim = NightBlack,
    surfaceContainerLowest = NightBlack,
    surfaceContainerLow = NightBlack,
    surfaceContainer = NightBlack,
    surfaceContainerHigh = NightBlack,
    surfaceContainerHighest = NightBlack,
    scrim = NightBlack,
)

@Composable
fun GloamingTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    /**
     * Overrides everything else when on. A user who turned this on is standing
     * outside in the dark, and the system's theme is not relevant to them.
     */
    nightVision: Boolean = false,
    content: @Composable () -> Unit,
) {
    val palette = when {
        nightVision -> Palettes.Night
        darkTheme -> Palettes.Dark
        else -> Palettes.Light
    }
    val colorScheme = if (nightVision) NightColorScheme else palette.toColorScheme(darkTheme)

    CompositionLocalProvider(LocalPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            content = content,
        )
    }
}

/**
 * Red on black over [content] while [on], and whatever theme surrounds it
 * otherwise.
 *
 * The same composition either way, rather than an if around [GloamingTheme]:
 * turning it on or off changes the colours below and keeps everything else,
 * so the bottom bar can go red as Find is chosen without being built again.
 */
@Composable
fun NightVisionWhen(on: Boolean, content: @Composable () -> Unit) {
    val palette = if (on) Palettes.Night else LocalPalette.current
    val colorScheme = if (on) NightColorScheme else MaterialTheme.colorScheme
    CompositionLocalProvider(LocalPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = MaterialTheme.typography,
            content = content,
        )
    }
}
