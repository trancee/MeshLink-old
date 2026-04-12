package io.meshlink.sample

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// ── Semantic colors shared across all screens ───────────────────

/** Semantic color tokens for signal quality, severity, and status. */
@Immutable
data class MeshColors(
    val signalGood: Color = Color(0xFF4CAF50),
    val signalFair: Color = Color(0xFFFFC107),
    val signalPoor: Color = Color(0xFFF44336),
    val severityInfo: Color = Color(0xFF4CAF50),
    val severityWarn: Color = Color(0xFFFFC107),
    val severityError: Color = Color(0xFFF44336),
    val severityFatal: Color = Color(0xFF9C27B0),
)

val LocalMeshColors = staticCompositionLocalOf { MeshColors() }

// ── Theme ───────────────────────────────────────────────────────

private val MeshBlue = Color(0xFF1976D2)
private val MeshBlueLight = Color(0xFF63A4FF)

private val LightColors = lightColorScheme(
    primary = MeshBlue,
    onPrimary = Color.White,
    secondary = MeshBlueLight,
    tertiary = Color(0xFF4CAF50),
)

private val DarkColors = darkColorScheme(
    primary = MeshBlueLight,
    onPrimary = Color.Black,
    secondary = MeshBlue,
    tertiary = Color(0xFF81C784),
)

@Composable
fun MeshLinkTheme(content: @Composable () -> Unit) {
    val darkTheme = isSystemInDarkTheme()
    val colorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context)
            else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }

    MaterialTheme(colorScheme = colorScheme) {
        androidx.compose.runtime.CompositionLocalProvider(
            LocalMeshColors provides MeshColors(),
            content = content,
        )
    }
}
