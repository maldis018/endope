package dev.aldis.endope.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

private val LightColors = lightColorScheme(
    primary = EndopeTeal40,
    onPrimary = EndopeOnTeal40,
    primaryContainer = EndopeTealContainer40,
    onPrimaryContainer = EndopeOnTealContainer40,
    secondary = EndopeSlate40,
    tertiary = EndopeCoral40,
    background = EndopeBackground40,
    onBackground = EndopeOnBackground40,
    surface = EndopeBackground40,
    onSurface = EndopeOnBackground40,
    surfaceVariant = EndopeSurfaceVariant40,
    onSurfaceVariant = EndopeOnSurfaceVariant40,
    outline = EndopeOutline40,
    onSecondary = EndopeOnSlate40,
    secondaryContainer = EndopeSlateContainer40,
    onSecondaryContainer = EndopeOnSlateContainer40,
    onTertiary = EndopeOnCoral40,
    tertiaryContainer = EndopeCoralContainer40,
    onTertiaryContainer = EndopeOnCoralContainer40,
    surfaceDim = EndopeSurfaceDim40,
    surfaceBright = EndopeSurfaceBright40,
    surfaceContainerLowest = EndopeSurfaceContainerLowest40,
    surfaceContainerLow = EndopeSurfaceContainerLow40,
    surfaceContainer = EndopeSurfaceContainer40,
    surfaceContainerHigh = EndopeSurfaceContainerHigh40,
    surfaceContainerHighest = EndopeSurfaceContainerHighest40,
    outlineVariant = EndopeOutlineVariant40,
    inverseSurface = EndopeInverseSurface40,
    inverseOnSurface = EndopeInverseOnSurface40,
    inversePrimary = EndopeInversePrimary40,
    primaryFixed = EndopePrimaryFixed,
    primaryFixedDim = EndopePrimaryFixedDim,
    onPrimaryFixed = EndopeOnPrimaryFixed,
    onPrimaryFixedVariant = EndopeOnPrimaryFixedVariant,
    secondaryFixed = EndopeSecondaryFixed,
    secondaryFixedDim = EndopeSecondaryFixedDim,
    onSecondaryFixed = EndopeOnSecondaryFixed,
    onSecondaryFixedVariant = EndopeOnSecondaryFixedVariant,
    tertiaryFixed = EndopeTertiaryFixed,
    tertiaryFixedDim = EndopeTertiaryFixedDim,
    onTertiaryFixed = EndopeOnTertiaryFixed,
    onTertiaryFixedVariant = EndopeOnTertiaryFixedVariant,
    scrim = EndopeScrim,
)

private val DarkColors = darkColorScheme(
    primary = EndopeTeal80,
    onPrimary = EndopeOnTeal80,
    primaryContainer = EndopeTealContainer80,
    onPrimaryContainer = EndopeOnTealContainer80,
    secondary = EndopeSlate80,
    tertiary = EndopeCoral80,
    background = EndopeBackground80,
    onBackground = EndopeOnBackground80,
    surface = EndopeBackground80,
    onSurface = EndopeOnBackground80,
    surfaceVariant = EndopeSurfaceVariant80,
    onSurfaceVariant = EndopeOnSurfaceVariant80,
    outline = EndopeOutline80,
    onSecondary = EndopeOnSlate80,
    secondaryContainer = EndopeSlateContainer80,
    onSecondaryContainer = EndopeOnSlateContainer80,
    onTertiary = EndopeOnCoral80,
    tertiaryContainer = EndopeCoralContainer80,
    onTertiaryContainer = EndopeOnCoralContainer80,
    surfaceDim = EndopeSurfaceDim80,
    surfaceBright = EndopeSurfaceBright80,
    surfaceContainerLowest = EndopeSurfaceContainerLowest80,
    surfaceContainerLow = EndopeSurfaceContainerLow80,
    surfaceContainer = EndopeSurfaceContainer80,
    surfaceContainerHigh = EndopeSurfaceContainerHigh80,
    surfaceContainerHighest = EndopeSurfaceContainerHighest80,
    outlineVariant = EndopeOutlineVariant80,
    inverseSurface = EndopeInverseSurface80,
    inverseOnSurface = EndopeInverseOnSurface80,
    inversePrimary = EndopeInversePrimary80,
    primaryFixed = EndopePrimaryFixed,
    primaryFixedDim = EndopePrimaryFixedDim,
    onPrimaryFixed = EndopeOnPrimaryFixed,
    onPrimaryFixedVariant = EndopeOnPrimaryFixedVariant,
    secondaryFixed = EndopeSecondaryFixed,
    secondaryFixedDim = EndopeSecondaryFixedDim,
    onSecondaryFixed = EndopeOnSecondaryFixed,
    onSecondaryFixedVariant = EndopeOnSecondaryFixedVariant,
    tertiaryFixed = EndopeTertiaryFixed,
    tertiaryFixedDim = EndopeTertiaryFixedDim,
    onTertiaryFixed = EndopeOnTertiaryFixed,
    onTertiaryFixedVariant = EndopeOnTertiaryFixedVariant,
    scrim = EndopeScrim,
)

/**
 * Material 3 theme for the app, light or dark with the system ([darkTheme]). Uses the wallpaper-derived dynamic scheme
 * on API 31+ when [dynamicColor] is true, and the static teal scheme otherwise. The viewer paints its own black on top and
 * does not depend on either.
 */
@Composable
fun EndopeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }

    MaterialTheme(colorScheme = colorScheme, content = content)
}
