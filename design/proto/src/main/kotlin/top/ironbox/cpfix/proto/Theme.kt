package top.ironbox.cpfix.proto

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/**
 * Fixed identity colours, the same in the power path and every chart: charger orange, pumps blue,
 * battery aqua (dataviz reference slots 1-3, validated all-pairs in both modes). The 5 V buck path
 * is neutral grey from the Material scheme. Status colours (limit / anomaly / ok) only appear
 * together with an icon.
 */
@Immutable
data class Identity(
    val charger: Color,
    val pump: Color,
    val battery: Color,
    val warn: Color,
    val onWarn: Color,
    val critical: Color,
    val onCritical: Color,
    val good: Color,
)

private val LightIdentity = Identity(
    charger = Color(0xFFF47230),
    pump = Color(0xFF257DE0),
    battery = Color(0xFF00B894),
    warn = Color(0xFFFBB315),
    onWarn = Color(0xFF0B0B0B),
    critical = Color(0xFFDC3C3D),
    onCritical = Color.White,
    good = Color(0xFF0AAC23),
)

private val DarkIdentity = Identity(
    charger = Color(0xFFE76624),
    pump = Color(0xFF338CED),
    battery = Color(0xFF00A888),
    warn = Color(0xFFFBB315),
    onWarn = Color(0xFF0B0B0B),
    critical = Color(0xFFDC3C3D),
    onCritical = Color.White,
    good = Color(0xFF0AAC23),
)

val LocalIdentity = staticCompositionLocalOf { LightIdentity }

@Composable
fun ProtoTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scheme = if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    CompositionLocalProvider(LocalIdentity provides if (dark) DarkIdentity else LightIdentity) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
