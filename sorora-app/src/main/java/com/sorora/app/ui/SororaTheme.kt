package com.sorora.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.sorora.core.Layer

/**
 * Colours for the five phases of the cycle.
 *
 * These are named for what the layer *does*, not for the hue that happens to
 * represent it, because the same role is read in two places — a message row in
 * Console and a chain row in Ledger — and the two must agree. Renaming a hue should
 * never mean touching either screen.
 */
data class LayerColors(
    /** PERCEPTION — what came in from outside. */
    val intake: Color,
    /** COGNITION — the model thinking, and the money that costs. */
    val deliberation: Color,
    /** ACTION — something happened to the world. */
    val actuation: Color,
    /** METACOGNITION — the system's opinion of its own last move. */
    val reflection: Color,
    /** GOVERNANCE — a gate opened, held, or refused. */
    val verdict: Color,
) {
    fun forLayer(layer: Layer): Color = when (layer) {
        Layer.PERCEPTION -> intake
        Layer.COGNITION -> deliberation
        Layer.ACTION -> actuation
        Layer.METACOGNITION -> reflection
        Layer.GOVERNANCE -> verdict
    }
}

private val DarkLayerColors = LayerColors(
    intake = Color(0xFF7FB3D5),
    deliberation = Color(0xFFB39DDB),
    actuation = Color(0xFF80CBC4),
    reflection = Color(0xFFFFCC80),
    verdict = Color(0xFFEF9A9A),
)

private val LightLayerColors = LayerColors(
    intake = Color(0xFF1A5276),
    deliberation = Color(0xFF4527A0),
    actuation = Color(0xFF00695C),
    reflection = Color(0xFFE65100),
    verdict = Color(0xFFB71C1C),
)

val LocalLayerColors = staticCompositionLocalOf { DarkLayerColors }

private val DarkScheme = darkColorScheme(
    primary = Color(0xFFB39DDB),
    onPrimary = Color(0xFF1A1626),
    secondary = Color(0xFF80CBC4),
    background = Color(0xFF101014),
    surface = Color(0xFF17171D),
    surfaceVariant = Color(0xFF23232C),
    onBackground = Color(0xFFE6E6EA),
    onSurface = Color(0xFFE6E6EA),
    error = Color(0xFFEF9A9A),
)

private val LightScheme = lightColorScheme(
    primary = Color(0xFF4527A0),
    secondary = Color(0xFF00695C),
    background = Color(0xFFFAFAFC),
    surface = Color(0xFFFFFFFF),
    error = Color(0xFFB71C1C),
)

/** Dark-first: this is a console, and consoles are read at night. */
@Composable
fun SororaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val layerColors = if (darkTheme) DarkLayerColors else LightLayerColors
    CompositionLocalProvider(LocalLayerColors provides layerColors) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkScheme else LightScheme,
            content = content,
        )
    }
}
