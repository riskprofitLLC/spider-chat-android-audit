package spider.chat.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Typography

// Типографическая шкала с ролями: display / headline / title / body / label.
// Monospace — для ключей, room_id и адресов узлов.
data class SpiderTypography(
    val display: TextStyle,
    val headline: TextStyle,
    val title: TextStyle,
    val body: TextStyle,
    val label: TextStyle,
    val monospace: TextStyle
)

val SpiderDefaultTypography = SpiderTypography(
    display = TextStyle(fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold),
    headline = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
    title = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    body = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    label = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    monospace = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontFamily = FontFamily.Monospace)
)

val LocalSpiderTypography = staticCompositionLocalOf { SpiderDefaultTypography }

// Маппинг ролей в M3 Typography для стандартных компонентов.
fun SpiderTypography.toMaterialTypography(): Typography {
    val base = Typography()
    return base.copy(
        displayLarge = display,
        headlineMedium = headline,
        titleLarge = title,
        titleMedium = title,
        bodyLarge = body,
        bodyMedium = body,
        bodySmall = label,
        labelLarge = label,
        labelMedium = label,
        labelSmall = label
    )
}
