package spider.chat.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme

// Семантические роли цвета продукта. В экранах запрещены сырые hex —
// только эти роли через LocalSpiderColors / MaterialTheme.colorScheme.
data class SpiderSemanticColors(
    val surface: Color,
    val onSurface: Color,
    val surfaceVariant: Color,
    val onSurfaceVariant: Color,
    val primary: Color,
    val onPrimary: Color,
    val error: Color,
    val onError: Color,
    val success: Color,
    val onSuccess: Color,
    val warning: Color,
    val onWarning: Color,
    val outline: Color
)

val SpiderLightColors = SpiderSemanticColors(
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A1B1E),
    surfaceVariant = Color(0xFFE7EAF3),
    onSurfaceVariant = Color(0xFF44474E),
    primary = Color(0xFF3B5BDB),
    onPrimary = Color(0xFFFFFFFF),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    success = Color(0xFF237A33),
    onSuccess = Color(0xFFFFFFFF),
    warning = Color(0xFFF08C00),
    onWarning = Color(0xFF212529),
    outline = Color(0xFF74777F)
)

val SpiderDarkColors = SpiderSemanticColors(
    surface = Color(0xFF141519),
    onSurface = Color(0xFFE6E6EA),
    surfaceVariant = Color(0xFF23252C),
    onSurfaceVariant = Color(0xFFC3C6CE),
    primary = Color(0xFF8FA8F0),
    onPrimary = Color(0xFF0B1020),
    error = Color(0xFFFF8787),
    onError = Color(0xFF2B0A0A),
    success = Color(0xFF69DB7C),
    onSuccess = Color(0xFF0B2B12),
    warning = Color(0xFFFFD43B),
    onWarning = Color(0xFF3B2F00),
    outline = Color(0xFF8A8D96)
)

val LocalSpiderColors = staticCompositionLocalOf { SpiderLightColors }

// Маппинг семантических ролей в Material3 ColorScheme, чтобы стандартные
// компоненты M3 подхватывали ту же палитру.
fun SpiderSemanticColors.toMaterialColorScheme(dark: Boolean): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = primary,
        onPrimary = onPrimary,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = onSurfaceVariant,
        error = error,
        onError = onError,
        outline = outline,
        background = surface,
        onBackground = onSurface
    )
}
