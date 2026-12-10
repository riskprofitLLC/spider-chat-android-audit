package spider.chat.ui.theme

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

// Токены радиусов и форм. Pill — для чипов и бейджей, circle — для аватаров.
data class SpiderShapes(
    val small: Shape,
    val medium: Shape,
    val large: Shape,
    val xLarge: Shape,
    val pill: Shape,
    val circle: Shape
)

val SpiderDefaultShapes = SpiderShapes(
    small = RoundedCornerShape(4.dp),
    medium = RoundedCornerShape(8.dp),
    large = RoundedCornerShape(12.dp),
    xLarge = RoundedCornerShape(16.dp),
    pill = RoundedCornerShape(999.dp),
    circle = CircleShape
)

val LocalSpiderShapes = staticCompositionLocalOf { SpiderDefaultShapes }
