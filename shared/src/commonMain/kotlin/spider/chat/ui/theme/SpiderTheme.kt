package spider.chat.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider

// Единая тема продукта: светлая/тёмная палитра, типографика, сетка отступов,
// формы. Клиенты оборачивают корень приложения в SpiderTheme и дальше
// используют только токены — сырые hex и MaterialTheme напрямую запрещены.
@Composable
fun SpiderTheme(
    darkTheme: Boolean = false,
    content: @Composable () -> Unit
) {
    val semantic = if (darkTheme) SpiderDarkColors else SpiderLightColors
    CompositionLocalProvider(
        LocalSpiderColors provides semantic,
        LocalSpiderTypography provides SpiderDefaultTypography,
        LocalSpiderSpacing provides SpiderDefaultSpacing,
        LocalSpiderShapes provides SpiderDefaultShapes
    ) {
        MaterialTheme(
            colorScheme = semantic.toMaterialColorScheme(dark = darkTheme),
            typography = SpiderDefaultTypography.toMaterialTypography()
        ) {
            content()
        }
    }
}
