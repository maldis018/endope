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
    secondary = EndopeSlate40,
    tertiary = EndopeCoral40,
)

private val DarkColors = darkColorScheme(
    primary = EndopeTeal80,
    secondary = EndopeSlate80,
    tertiary = EndopeCoral80,
)

/**
 * Material 3 theme for the app. Uses the wallpaper-derived dynamic scheme on API 31+ when
 * [dynamicColor] is true, and the static teal scheme otherwise.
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
