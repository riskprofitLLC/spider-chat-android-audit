package spider.chat.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Сетка отступов: все значения кратны базовой единице 4.dp.
data class SpiderSpacing(
    val xSmall: Dp,
    val small: Dp,
    val medium: Dp,
    val large: Dp,
    val xLarge: Dp,
    val xxLarge: Dp
)

val SpiderDefaultSpacing = SpiderSpacing(
    xSmall = 4.dp,
    small = 8.dp,
    medium = 12.dp,
    large = 16.dp,
    xLarge = 24.dp,
    xxLarge = 32.dp
)

val LocalSpiderSpacing = staticCompositionLocalOf { SpiderDefaultSpacing }
